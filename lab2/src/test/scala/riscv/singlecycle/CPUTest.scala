// Copyright 2021 Howard Lau
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
整机（系统级）测试：把 InstructionROM、ROMLoader、Memory(RAM) 与 CPU 拼成一个最小
计算机，加载真实的.asmbin 程序跑很多拍，最后通过调试读口检查内存/寄存器/CSR 的结果。
本文件含 4 个测试类：
1) FibonacciTest：递归算 fib(10)，结果 55 应写到内存地址 0x4；
2) QuicksortTest：把 10 个数快排，结果 0..9 应依次落在内存 0x4,0x8,...,0x28；
3) ByteAccessTest：sb/lw 字节访存，检查寄存器 x5/x6/x1；
4) SimpleTrapTest（★验收重点）：验证完整中断链——main 先写 0xDEADBEEF 并开中断，
测试台注入 interrupt_flag=1（模拟 Timer 的 bit0 请求），CPU 应陷入 trap 处理程序、
把内存 0x4 改写为 0x2022，再 mret 返回；最后查 mstatus=0x1888、mcause=0x80000007。
连接关系：TestTopModule 是测试专用顶层，模拟板级 Top 的接法（ROM 加载到 RAM 入口 0x1000、
CPU 四分频时钟、加载期间总线归 ROMLoader、加载完归 CPU），但不带 VGA/UART/Timer 等外设，
中断请求改由测试台直接 poke interrupt_flag 注入，方便单独验证 CPU+CLINT+CSR。
ChiselTest 语义速记：poke = 给输入端口赋值（保持到下次 poke）；expect = 立即断言当前
输出值等于期望（不推进时钟）；clock.step(n) = 推进 n 个顶层时钟周期（寄存器在边沿更新）。
可能的验收问题：
Q1：为什么 CPU 要四分频？ A：Memory 是 SyncReadMem，读数据要等一拍才出；CPU 慢 4 倍，
地址保持 4 个顶层周期，同步读数据来得及稳定，模拟板级 Top 的做法。
Q2：SimpleTrapTest 里 flag 只拉高 5 拍就清掉，为什么？ A：5 个顶层周期保证至少包含
一个 CPU 时钟边沿让 CLINT 采样到请求；随后清掉是防止 mret 恢复 MIE 后立刻再次陷入。
Q3：mcause 为什么是 0x80000007？ A：最高位 1 表示异步中断，低位原因码 7 = 机器定时器中断。
Q4：为什么检查内存前要先 poke 地址再 step 一拍？ A：调试读口走 SyncReadMem 同步读，
地址给出后要等一个时钟边沿，debug_read_data 才是该地址的数据。
*/
package riscv.singlecycle // 包名：单周期 CPU 的测试都放在 riscv.singlecycle 下

import board.basys3.BootStates // 导入板级启动状态枚举（本文件实际未使用，属遗留导入）
import chisel3._ // Chisel 硬件描述语言本体：Module/Bundle/RegInit/Mux/when 等
import chiseltest._ // ChiselTest 测试框架：test()、poke、expect、clock.step
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：behavior of / it should
import peripheral.{InstructionROM, Memory, ROMLoader} // 外设：指令 ROM、数据 RAM、ROM 加载器
import riscv.core.{CPU, CSRRegister, ProgramCounter} // CPU 顶层；CSRRegister 是 CSR 地址常量表（ProgramCounter 本文件未直接用）
import riscv.{Parameters, TestAnnotations} // 全局参数（位宽/入口地址等）与测试标注（后端/VCD 开关）

import java.nio.{ByteBuffer, ByteOrder} // Java 字节缓冲工具（本文件实际未使用，属遗留导入）


// 测试顶层：加载指定 asmbin 程序，并把 CPU 接上内存。exeFilename 是 elaboration 期参数
// （Scala 字符串，生成电路时决定加载哪个程序），不是硬件信号。
class TestTopModule(exeFilename: String) extends Module { // 继承 Module 即成为一个硬件模块，自带 clock/reset
val io = IO(new Bundle { // 定义顶层端口集合；Bundle 是把多根信号打包成一个接口
val mem_debug_read_address = Input(UInt(Parameters.AddrWidth)) // 输入：调试读内存的字节地址，32 位（AddrWidth=32.W）
val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输入：调试读通用寄存器的编号，5 位（32 个寄存器）
val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入：调试读 CSR 的地址，12 位（如 mstatus=0x300）
val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth)) // 输入：外设中断请求位向量，32 位；bit0=Timer、bit1=UART（板级由 Cat 拼出）


val regs_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：被选通用寄存器的值，32 位
val mem_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：被选内存字的值，32 位（同步读，晚一拍）
val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：被选 CSR 的值，32 位
val pc_debug_read = Output(UInt(Parameters.AddrWidth)); // 输出：当前取指地址（即 PC），32 位，供观察程序跑到哪
}) // IO(...) 把 Bundle 声明为模块的真实端口；分号可有可无，不影响语义

val mem = Module(new Memory(8192)) // 实例化数据 RAM：8192 个 32 位字 = 32KB；Module(...) 把子模块嵌进本模块
val instruction_rom = Module(new InstructionROM(exeFilename)) // 实例化指令 ROM：elaboration 时读入 asmbin 文件内容
val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // 实例化加载器：capacity 是 ROM 字数（含末尾 3 条 NOP），决定搬运多少字

rom_loader.io.rom_data:= instruction_rom.io.data // 连线：ROM 当前地址读出的数据送给加载器（:= 是硬件连接/赋值，不是软件赋值）
rom_loader.io.load_address:= Parameters.EntryAddress // 加载目标基址 = 入口地址 0x1000，程序从 RAM 的 0x1000 开始放
instruction_rom.io.address:= rom_loader.io.rom_address // 连线：加载器给出的字索引作为 ROM 读地址（注意是字索引不是字节地址）

val CPU_clkdiv = RegInit(UInt(2.W), 0.U) // 2 位分频计数寄存器，RegInit 表示复位值为 0；0→1→2→3→0 循环
val CPU_tick = Wire(Bool()) // 组合线：本周期是否为 CPU 的“节拍”周期（1 位布尔）
val CPU_next = Wire(UInt(2.W)) // 组合线：分频计数器的下一值，2 位
CPU_next:= Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U) // Mux(条件,真值,假值)：数到 3 就回 0，否则加 1；=== 是硬件相等比较
CPU_tick:= CPU_clkdiv === 0.U // 计数为 0 的那个周期 tick=1，即每 4 个顶层周期 tick 高电平一次
CPU_clkdiv:= CPU_next // 寄存器下一值连接：每个顶层时钟边沿，计数器更新为 CPU_next

withClock(CPU_tick.asClock) { // ★重点：括号内实例化的模块改用 tick 作时钟——tick 上升沿（计数 3→0 时）CPU 才走一拍，即四分频
val cpu = Module(new CPU) // 实例化单周期 CPU（含 IF/ID/EX/MEM/WB + CSR + CLINT），跑在分频时钟上
cpu.io.instruction_valid:= rom_loader.io.load_finished // 告诉 CPU 指令是否有效：程序没搬完前为 0，CPU 不取指执行
mem.io.instruction_address:= cpu.io.instruction_address // CPU 的取指地址（PC）送 RAM 的取指读口（指令和数据同在 RAM，冯·诺依曼结构）
cpu.io.instruction:= mem.io.instruction // RAM 取指口读出的 32 位指令送回 CPU
cpu.io.interrupt_flag:= io.interrupt_flag // 测试台注入的中断请求直通 CPU（内部由 CLINT 决策是否陷入）

when(!rom_loader.io.load_finished) { // when 是硬件条件连接：加载未完成时走这一支（! 是逻辑非）
rom_loader.io.bundle <> mem.io.bundle // <> 是双向批量连接：加载器作为主设备占用 RAM 总线，逐字把程序写进 RAM
cpu.io.memory_bundle.read_data:= 0.U // 加载期间 CPU 访存读数据给 0，避免 CPU 侧输入悬空（此时 CPU 本就不执行）
}.otherwise { // otherwise = when 条件不成立时的另一支，相当于 else
rom_loader.io.bundle.read_data:= 0.U // 加载完成后加载器退出总线，其读数据输入给 0 占位，避免悬空
cpu.io.memory_bundle <> mem.io.bundle // ★总线切换：RAM 数据口改接 CPU，之后 load/store 都走这条路
} // 注意 Chisel 语义：同一信号多处赋值时后赋值覆盖先赋值，when/otherwise 两支互斥所以不会冲突

cpu.io.regs_debug_read_address:= io.regs_debug_read_address // 调试口直通：选哪个通用寄存器
cpu.io.csr_regs_debug_read_address:= io.csr_regs_debug_read_address // 调试口直通：选哪个 CSR
io.regs_debug_read_data:= cpu.io.regs_debug_read_data // 调试口直通：读出的通用寄存器值送到顶层
io.csr_regs_debug_read_data:= cpu.io.csr_regs_debug_read_data // 调试口直通：读出的 CSR 值送到顶层
io.pc_debug_read:= cpu.io.instruction_address // 把当前 PC 引到顶层方便观察（本文件各测试其实没检查它）
} // withClock 作用域结束；mem/rom_loader 在作用域外，跑顶层全速时钟，所以搬运和同步读都比 CPU 快

mem.io.debug_read_address:= io.mem_debug_read_address // 顶层调试读地址送 RAM 的调试读口（与 CPU 访存口独立的第三个读口）
io.mem_debug_read_data:= mem.io.debug_read_data // RAM 调试读数据送顶层；SyncReadMem 同步读，地址给出后下一拍才有效
} // TestTopModule 结束：它只做连线和分频，本身没有复杂逻辑


class FibonacciTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类：AnyFlatSpec 提供 behavior/it 语法，ChiselScalatestTester 提供 test()
behavior of "Single Cycle CPU with CSR and CLINT" // 描述被测对象（只是报告里的名字，不影响运行）
it should "calculate recursively fibonacci(10)" in { // 一条用例：递归计算 fib(10)（csrc/fibonacci.c，main 把结果写到地址 0x4）
test(new TestTopModule("fibonacci.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 实例化顶层并加载 fibonacci 程序；annos 选仿真后端并开 VCD；c 是被测电路句柄
for (i <- 1 to 50) { // Scala 循环（测试台软件逻辑，不是硬件）：分 50 段推进仿真
c.clock.step(1000) // 每段推进 1000 个顶层周期（=250 个 CPU 周期），总共 50000 顶层周期足够递归算完
c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释）——周期性 poke 一个变化的输入，防止 ChiselTest 因“长时间无激励”判定超时；地址本身无意义
} // 循环结束：此时程序应已把 fib(10)=55 写进内存并停在死循环里

c.io.mem_debug_read_address.poke(4.U) // 把调试读地址设为字节地址 4（fibonacci.c 里 *(int*)4 的位置）
c.clock.step() // 推进一步：SyncReadMem 同步读，地址寄存一拍后数据才出现在输出上
c.io.mem_debug_read_data.expect(55.U) // 断言读出 55：fib(10)=55（fib(1)=fib(2)=1），证明递归调用/栈/加法/访存整条链正确
} // test 块结束，仿真资源自动释放
} // it 用例结束
} // FibonacciTest 结束

class QuicksortTest extends AnyFlatSpec with ChiselScalatestTester { // 快排整机测试类，结构与上一个相同
behavior of "Single Cycle CPU with CSR and CLINT" // 被测对象描述（报告用）
it should "quicksort 10 numbers" in { // 用例：对 10 个数快速排序（csrc/quicksort.c，数组初值 6,2,4,5,3,1,0,9,... 排完应为 0..9）
test(new TestTopModule("quicksort.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 加载 quicksort 程序建电路，c 为句柄
for (i <- 1 to 50) { // 同样分 50 段推进，避免单次 step 太长触发超时判定
c.clock.step(1000) // 每段 1000 个顶层周期，总计 50000 周期等排序完成
c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释）：周期性 poke 变化值防超时，地址内容无意义
} // 等待结束，数组应已排好序
for (i <- 1 to 10) { // 逐个检查排序结果的 10 个元素
c.io.mem_debug_read_address.poke((4 * i).U) // 第 i 个结果在字节地址 4*i（0x4,0x8,...,0x28），每字 4 字节
c.clock.step() // 推进一步等同步读数据有效
c.io.mem_debug_read_data.expect((i - 1).U) // 断言该位置等于 i-1，即内存里依次是 0,1,2,...,9，证明快排的比较/交换/递归都对
} // 10 个元素全部检查完
} // test 块结束
} // it 用例结束
} // QuicksortTest 结束

class ByteAccessTest extends AnyFlatSpec with ChiselScalatestTester { // 字节访存测试类（程序 csrc/sb.S，手写汇编）
behavior of "Single Cycle CPU with CSR and CLINT" // 被测对象描述（报告用）
it should "store and load single byte" in { // 用例：sb 存单字节、lw 读整字，验证 write_strobe 字节使能只改目标字节
test(new TestTopModule("sb.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 加载 sb 程序：a0=0x4，t0=0xDEADBEEF，sb t0,0(a0) 后 lw t1；s2=0x15，sb s2,1(a0) 后 lw ra
for (i <- 1 to 500) { // sb 程序很短，500 个顶层周期（125 个 CPU 周期）足够跑完并进入 loop 死循环
c.clock.step() // 每次推进一步（无参 step() = step(1)）
c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释）：周期性 poke 防超时，地址无意义
} // 等待结束，下面直接查寄存器（寄存器调试读是组合读，不需要 step）
c.io.regs_debug_read_address.poke(5.U) // 选 x5（t0）：程序里 li t0,0xDEADBEEF
c.io.regs_debug_read_data.expect(0xDEADBEEFL.U) // 断言 x5=0xDEADBEEF（L 后缀让 Scala 字面量按 Long 解析，避免 32 位溢出）；证明立即数装载正确
c.io.regs_debug_read_address.poke(6.U) // 选 x6（t1）：sb 只存了 t0 的最低字节 0xEF 到地址 4，随后 lw t1,0(a0) 读回整字
c.io.regs_debug_read_data.expect(0xEF.U) // 断言 x6=0x000000EF：其余 3 字节原本为 0 且没被 sb 破坏，证明字节使能只写了 byte0
c.io.regs_debug_read_address.poke(1.U) // 选 x1（ra）：sb s2(0x15),1(a0) 把 byte1 改成 0x15 后 lw ra,0(a0)
c.io.regs_debug_read_data.expect(0x15EF.U) // 断言 x1=0x000015EF：byte1=0x15、byte0 仍是 0xEF，证明 sb 按地址低 2 位选对了字节通道（小端序）
} // test 块结束
} // it 用例结束
} // ByteAccessTest 结束

// 验证的不是单一模块，而是从 CPU 执行到 CLINT 响应的完整路径（原注释，保留）。
// ★SimpleTrapTest 详细剧本（程序 csrc/simpletest.c + csrc/init.S）：
// ① _start 设栈指针 sp=0x10000000 后 call main；
// ② main 先把 0xDEADBEEF 写到内存 0x4，再 call enable_interrupt：
// 它把 mtvec 设为 __trap_entry 入口、把 mstatus 写成 0x1888（bit3 MIE=1 全局开中断、
// bit7 MPIE=1、bit12:11 MPP=11 机器模式），然后 main 进入 for(;;) 死循环等中断；
// ③ 测试台 poke interrupt_flag=1（bit0，模拟 Timer 到期请求），CLINT 在某个 CPU 拍发现
// flag≠0 且 MIE=1，于是陷入：mepc←下一条 PC、mcause←0x80000007、
// mstatus 的 MPIE←原 MIE=1 且 MIE←0（关中断防嵌套），PC 跳到 mtvec；
// ④ __trap_entry 把通用寄存器压栈，读 mepc/mcause 作参数 call trap_handler，
// C 函数把内存 0x4 改写为 0x2022；恢复寄存器后 mret：PC←mepc、MIE←MPIE 恢复为 1；
// ⑤ 测试台最后查 mstatus 回到 0x1888、mcause 保留 0x80000007、内存 0x4 变成 0x2022。
// 追问预案：为什么不用真 Timer 而直接 poke flag？——把“中断源”与“中断响应”解耦，
// 本测试只验 CPU/CLINT/CSR 的响应链，Timer 本身由 TimerTest 单独验。
class SimpleTrapTest extends AnyFlatSpec with ChiselScalatestTester { // 中断整机测试类，本文件最重要的一个
behavior of "Single Cycle CPU with CSR and CLINT" // 被测对象描述（报告用）
it should "jump to trap handler and then return" in { // 用例名直说意图：跳到 trap 处理程序并返回
test(new TestTopModule("simpletest.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 加载 simpletest 程序（simpletest.c+init.S 编译而成）
for (i <- 1 to 1000) { // 先给程序 1000 个顶层周期（250 个 CPU 周期）完成启动、写内存、开中断、进死循环
c.clock.step() // 推进一步
c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释）：周期性 poke 防超时
} // 此时 main 应已写完 0xDEADBEEF 并在 for(;;) 里等中断（MIE 已打开）
c.io.mem_debug_read_address.poke(4.U) // 调试读地址设为 0x4（main 写标记的位置）
c.clock.step() // 推进一步等同步读数据有效
// 主程序先写地址 0x4 为 0xDEADBEEF，证明正常执行阶段完成（原注释，保留）。
c.io.mem_debug_read_data.expect(0xDEADBEEFL.U) // ★断言中断前内存 0x4=0xDEADBEEF：先证明程序正常跑通，后面变 0x2022 才归功于中断
// 外部请求模拟定时中断；发送后测试会清除请求（原注释，保留）。
c.io.interrupt_flag.poke(0x1.U) // ★注入中断请求：bit0=1 表示 Timer 请求（板级 Cat(uart,timer) 中 timer 在 bit0）
c.clock.step(5) // 拉高保持 5 个顶层周期：CPU 四分频，5 拍内必有至少一个 CPU 边沿让 CLINT 采样并陷入
c.io.interrupt_flag.poke(0.U) // ★清除请求：否则 mret 恢复 MIE=1 后会立刻再次陷入，检查时可能正卡在处理程序中途
for (i <- 1 to 1000) { // 再给 1000 个顶层周期，让 trap 入口压栈、trap_handler 改内存、恢复、mret 全部跑完
c.clock.step() // 推进一步
c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释）：周期性 poke 防超时
} // 此时应已 mret 回到 main 的死循环，MIE 已恢复
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // 选 CSR mstatus（地址 0x300）；CSR 调试读是组合读，无需 step
c.io.csr_regs_debug_read_data.expect(0x1888.U) // ★断言 mstatus=0x1888：陷入时 MIE 被清（曾变 0x1880），mret 后 MIE←MPIE 恢复，证明返回路径正确
c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE) // 选 CSR mcause（地址 0x342）
c.io.csr_regs_debug_read_data.expect(0x80000007L.U) // ★断言 mcause=0x80000007：最高位 1=异步中断、原因码 7=机器定时器中断，证明 CLINT 记对了原因且 mret 没清它
c.io.mem_debug_read_address.poke(0x4.U) // 调试读地址再设为 0x4
c.clock.step() // 推进一步等同步读数据有效
// trap_handler 已执行并将内存 0x4 改写为 0x2022（原注释，保留）。
c.io.mem_debug_read_data.expect(0x2022L.U) // ★最终断言内存 0x4=0x2022：只有 trap_handler 写过这个值，证明真的跳进去执行了处理程序
} // test 块结束
} // it 用例结束
} // SimpleTrapTest 结束：三条断言分别证明“返回恢复了状态、原因记录正确、处理程序真执行过”
