// Copyright 2021 Howard Lau
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

// ============================================================================
// 测试对象：整个单周期 CPU（整机测试，不再是单个模块）
// 测试内容：把 CPU、内存、指令 ROM、ROM 加载器连起来，跑三个真实程序，
//           最后从内存 / 寄存器里读结果并比对，验证整条数据通路和全部
//           控制信号配合起来是对的。
//   程序 1：fibonacci.asmbin——递归算 fib(10)，期望结果 55
//   程序 2：quicksort.asmbin——给 10 个数快排，期望排成 0～9
//   程序 3：sb.asmbin——字节存储 sb 后用 lw 读回整字，验证字节选通
//           （write_strobe）只改目标字节、其余字节保持不变。
//           注意：sb.S 源码里没有 lb/lbu，本用例验的是 sb + lw 的组合，
//           不验读字节的符号/零扩展（那在访存模块 MemoryAccess 里）。
// 测试方法：测试顶层模块 TestTopModule 提供调试读端口（mem_debug_read_address、
//           regs_debug_read_address），poke 要检查的地址、expect 读回的数据。
// 三个程序的源码在 lab1/csrc/ 下，.asmbin 是编译好的二进制，放在
//   lab1/src/main/resources/ 里，链接地址从 0x1000 起（link.lds），
//   与 Parameters.EntryAddress 一致。fibonacci/quicksort 由 init.S 的
//   _start 启动：先把栈指针 sp 设为 0x10000000，再 call main，main 返回后
//   在 loop 里死循环（j loop）——所以测试不用等程序“结束”，跑够周期后
//   直接查内存/寄存器里的结果即可，程序停在死循环里不会再改结果。
//   sb.S 是纯汇编，自带 _start，不走 init.S。
// 时钟关系（答题重点）：TestTopModule 里 CPU 用 4 分频时钟，内存、ROM、
//   ROM 加载器用默认时钟。c.clock.step(n) 推的是默认时钟；CPU 每 4 个
//   默认周期才走一拍（一条指令）。所以 step(50000) 约等于 CPU 执行
//   12500 条指令。分频的原因是内存是同步读（SyncReadMem），取指和访存
//   的数据要隔一拍才出来，给 CPU 降速留时序余量。
// 怎么运行：在 lab1 目录下执行（注意本文件没有名为 CPUTest 的类，
//           三个用例是三个独立的类，要分别点名）
//             sbt "testOnly riscv.singlecycle.FibonacciTest"
//             sbt "testOnly riscv.singlecycle.QuicksortTest"
//             sbt "testOnly riscv.singlecycle.ByteAccessTest"
// 可能的验收问题：
//   问：程序是怎么进到内存里去的？CPU 一上电就能执行吗？
//   答：不能。仿真开始时 ROM 加载器逐字把 .asmbin 从指令 ROM 搬到内存
//       0x1000 起的地址，搬完拉高 load_finished，CPU 的 instruction_valid
//       才变真、PC 才开始从 0x1000 前进；搬运期间 PC 停在入口、译码器
//       收到的是 NOP，不会乱执行。
//   问：为什么查内存结果前要 step() 一下，查寄存器却不用？
//   答：内存调试读是同步读（SyncReadMem），poke 地址后要等一个时钟沿
//       数据才出来；寄存器堆调试读是异步组合逻辑，地址一给立刻出数据。
//   问：循环里 poke 调试地址有什么用？地址为什么是 i*4？
//   答：纯粹防 ChiselTest 超时——长时间只 step 不交互会被判定卡死；
//       poke 什么地址无所谓，i*4 只是顺手给个变化的值，读出的数据
//       没有被 expect，不影响程序运行（调试读端口不干扰 CPU）。
//   问：fib(10) 为什么是 55？结果为什么存在地址 4？
//   答：fib 定义为 fib(1)=fib(2)=1，依次是 1,1,2,3,5,8,13,21,34,55，
//       第 10 项是 55；地址 4 是 fibonacci.c 里写死的 *(int *)(4)，
//       特意选低地址方便测试读回（地址 0 留空不用，避免和空指针混淆）。
// ============================================================================

package riscv.singlecycle // 本文件属于 riscv.singlecycle 包，三个测试类的全限定名都带这个前缀


import chisel3._ // Chisel 核心库：提供 Module、Bundle、IO、RegInit、Mux、when、withClock 等硬件构造语法
import chiseltest._ // ChiselTest 库：提供 test、poke、expect、clock.step 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import peripheral.{InstructionROM, Memory, ROMLoader} // 三个外设模块：指令 ROM（装 .asmbin）、内存、ROM 加载器（把程序搬进内存）
import riscv.core.{CPU, ProgramCounter} // 被测的单周期 CPU；ProgramCounter 本文件没有直接引用（入口地址用的是 Parameters.EntryAddress），是冗余 import
import riscv.{Parameters, TestAnnotations} // Parameters 是全局参数（位宽、入口地址 0x1000）；TestAnnotations 提供仿真标注（Verilator + 写波形）

import java.nio.{ByteBuffer, ByteOrder} // JDK 字节缓冲工具，本文件没有用到（读 .asmbin 的逻辑在 InstructionROM 里），是冗余 import


// 测试顶层模块：把 CPU 与内存、外设连成一个能跑程序的最小系统。
// exeFilename 是要加载的程序文件名（如 "fibonacci.asmbin"）。
// 它相当于一块极简开发板：没有 UART/LED，只有 CPU + 内存 + 程序加载，
// 外加两个调试读端口让测试能“偷看”内存和寄存器的最终状态。
class TestTopModule(exeFilename: String) extends Module { // 顶层模块定义：构造参数 exeFilename 决定跑哪个程序，三个用例各传一个文件名
  val io = IO(new Bundle { // 定义顶层端口包 io：下面四个都是给测试用的调试端口，真实硬件里不存在
    // 调试端口：从外部指定要读的内存地址 / 寄存器编号，并读出数据
    val mem_debug_read_address = Input(UInt(Parameters.AddrWidth)) // 输入：要偷看的内存字节地址，32 位（AddrWidth=32.W）
    val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输入：要偷看的寄存器编号，5 位（32 个寄存器需要 log2(32)=5 位）
    val regs_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：读出的寄存器值，32 位；异步读，poke 地址后立刻有效
    val mem_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：读出的内存字，32 位；同步读，poke 地址后要 step 一拍才有效
  }) // 端口包定义结束

  // 8192 个字的内存（每字 4 字节，共 32KB）；指令 ROM（按文件名装载 .asmbin 程序）；
  // ROM 加载器负责在仿真开始时把程序从 ROM 搬进内存
  val mem = Module(new Memory(8192)) // 实例化内存：参数 8192 是字数（Memory 内部是 SyncReadMem(capacity, 每字 4 字节)），所以容量 8192 字=32KB；地址按字索引，字节地址右移 2 位选字
  val instruction_rom = Module(new InstructionROM(exeFilename)) // 实例化指令 ROM：按文件名从 resources 读 .asmbin，每 4 字节小端拼成一条指令，末尾还补 3 条 NOP；capacity 是指令条数
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // 实例化 ROM 加载器：告诉它程序共多少个字，它逐字搬运，搬完拉高 load_finished

  // ROM 加载器的接线：读 ROM 数据、从入口地址开始搬、向 ROM 提供读地址
  rom_loader.io.rom_data := instruction_rom.io.data // 加载器的数据输入接 ROM 的数据输出：当前要搬的那个字
  rom_loader.io.load_address := Parameters.EntryAddress // 加载起始地址 = 入口地址 0x1000：程序第 0 个字搬到内存 0x1000 处，与链接脚本和 PC 复位值三方一致
  instruction_rom.io.address := rom_loader.io.rom_address // ROM 的读地址由加载器提供：加载器内部计数器从 0 数到 capacity-1，逐个读出每个字

  // CPU 时钟 4 分频：2 位计数器 0→1→2→3 循环，只有计到 0 时才给 CPU 一个时钟沿，
  // 即 CPU 每 4 个测试时钟才走一拍（给 ROM 加载和内存访问留时序余量）
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U) // 2 位分频计数器寄存器，复位为 0；在默认时钟下每拍加 1
  val CPU_tick = Wire(Bool()) // CPU 时钟使能线：计数器为 0 时为真，将被当作 CPU 的时钟信号
  val CPU_next = Wire(UInt(2.W)) // 计数器的下一值（组合逻辑算出，下一拍存入 CPU_clkdiv）
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U) // 计数器模 4 循环：数到 3 就回 0，否则加 1（2 位寄存器本身也会自然回绕，这里写显式 Mux 更清楚）
  CPU_tick := CPU_clkdiv === 0.U // 计数器为 0 的那一拍 CPU_tick 为真；它每 4 个默认周期出现一次上升沿，CPU 就在那个沿上执行一条指令
  CPU_clkdiv := CPU_next // 把下一值写回计数器寄存器（默认时钟沿生效）
  // 注意：CPU_tick.asClock 是把普通信号当时钟用的“门控时钟”写法，
  // 仿真里没问题；内存仍跑默认时钟，所以 CPU 一拍之内内存能完成同步读。

  // withClock：花括号内的 CPU 使用分频后的时钟，其余模块（内存、ROM 加载器）
  // 仍使用默认时钟
  withClock(CPU_tick.asClock) { // 进入分频时钟域：块内实例化的 CPU 及其寄存器（PC、寄存器堆）都用 CPU_tick 作时钟
    val cpu = Module(new CPU) // 实例化被测单周期 CPU（内部含取指/译码/执行/访存/写回/寄存器堆）
    cpu.io.debug_read_address := 0.U // 先把 CPU 的寄存器调试读地址接 0（占位）；下面几行后又被接到顶层调试端口，Chisel 里后接的连接生效，这一行实际被覆盖
    // 程序搬完（load_finished 为真）才拉高 instruction_valid，CPU 开始取指执行
    cpu.io.instruction_valid := rom_loader.io.load_finished // 指令有效信号 = 加载完成标志：搬运期间为假，PC 停在 0x1000、译码收到 NOP；搬完变真，CPU 开始逐条执行
    mem.io.instruction_address := cpu.io.instruction_address // 内存的取指地址接 CPU 输出的 PC：CPU 说“下一条指令在哪个地址”，内存就读哪个字
    cpu.io.instruction := mem.io.instruction // 内存读出的指令字送回 CPU 的指令输入：这是取指通路（同步读，数据隔一拍到，分频时钟保证 CPU 采样时已稳定）


    // 程序还在搬运时：ROM 加载器接内存总线，CPU 的内存读数据强制给 0；
    // 搬运完成后：CPU 接内存总线，ROM 加载器的读数据给 0
    // 内存只有一条数据总线（bundle：地址/写数据/写使能/字节选通/读数据），
    // 加载器和 CPU 必须分时复用，下面这个 when 就是总线仲裁：
    when(!rom_loader.io.load_finished) { // 搬运未完成时走这一支
      rom_loader.io.bundle <> mem.io.bundle // 加载器的总线与内存总线双向直连（<> 是 Chisel 的批量连接）：加载器逐字往内存写程序
      cpu.io.memory_bundle.read_data := 0.U // CPU 的内存读数据强制给 0：此时 CPU 还没开始执行，给 0 防止它读到搬运途中的垃圾数据（其实 valid 为假时它也不会真正访存）
    }.otherwise { // 搬运完成后走这一支
      rom_loader.io.bundle.read_data := 0.U // 加载器的读数据给 0：它已退场，给个确定值避免悬空
      cpu.io.memory_bundle <> mem.io.bundle // CPU 的总线与内存总线直连：从此 lw/sw 等访存指令直接读写内存，程序正式运行
    } // 总线仲裁 when 结束

    // CPU 的寄存器调试读端口直通到顶层模块的调试端口
    cpu.io.debug_read_address := io.regs_debug_read_address // 顶层调试读地址送进 CPU（覆盖上面接 0 的占位连接，后接生效）：测试 poke 哪个编号，就偷看哪个寄存器
    io.regs_debug_read_data := cpu.io.debug_read_data // CPU 读出的寄存器值送到顶层输出：寄存器堆异步读，测试 poke 地址后不用 step 就能 expect
  } // withClock 分频时钟域结束；注意调试读是组合逻辑，跨时钟域偷看不受分频影响

  // 内存的调试读端口直通到顶层模块的调试端口
  mem.io.debug_read_address := io.mem_debug_read_address // 顶层调试读地址送进内存：测试 poke 字节地址，内存内部右移 2 位选字
  io.mem_debug_read_data := mem.io.debug_read_data // 内存读出的字送到顶层输出：同步读，测试 poke 地址后必须 step 一拍数据才更新
} // TestTopModule 类定义结束


// 程序 1：递归计算 fibonacci(10)，期望结果 55 存在内存地址 4 处
// 程序源码（lab1/csrc/fibonacci.c）：fib(a) 在 a==1 或 a==2 时返回 1，
// 否则返回 fib(a-1)+fib(a-2)；main 把 fib(10) 写到内存地址 4。
// 这个程序重度使用函数调用/返回（jal/jalr）、栈的压入弹出（sw/lw）、
// 分支（beq 等）和加法，是对整条数据通路的综合考验。
class FibonacciTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类 1：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 入口
  behavior of "Single Cycle CPU" // 声明用例描述的是“单周期 CPU”的行为
  it should "calculate recursively fibonacci(10)" in { // 用例标题：递归计算 fibonacci(10)
    test(new TestTopModule("fibonacci.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 实例化测试顶层并加载 fibonacci 程序（Verilator + 写波形）；c 是顶层句柄
      // 让 CPU 跑 50 × 1000 个测试时钟（CPU 是 4 分频，相当于约 12500 拍），
      // 足够跑完递归程序；循环里顺带 poke 调试地址，避免长时间无交互导致测试超时
      for (i <- 1 to 50) { // 外层循环 50 轮：把长跑拆成 50 段，每段之间 poke 一次防超时（ChiselTest 长时间只 step 会判定卡死）
        c.clock.step(1000) // 每段推进 1000 个默认时钟周期（约 250 条 CPU 指令）；50 段合计 50000 周期、约 12500 条指令，远多于递归 fib(10) 需要的指令数，多跑的时间程序停在死循环里
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释：避免超时）——poke 一个变化的调试地址只为重置超时计数，读出的数据不检查、不影响 CPU 运行
      } // 50 段长跑结束：程序早已算完并把 55 写到地址 4，现停在 init.S 的死循环里

      // 读内存地址 4，期望 fib(10) = 55
      c.io.mem_debug_read_address.poke(4.U) // 调试读地址 poke 为 4：fibonacci.c 里 *(int *)(4) 写死的结果存放地址（字节地址 4，即内存第 1 个字）
      c.clock.step() // 推进 1 个默认周期：内存调试读是同步读，地址给出后要等一个时钟沿数据才出现在 mem_debug_read_data 上，这一步不能省
      c.io.mem_debug_read_data.expect(55.U) // ★核心断言：地址 4 的字应为 55。fib 数列 1,1,2,3,5,8,13,21,34,55，第 10 项是 55；对上说明递归调用、栈、分支、加法、访存全对
    } // test 花括号结束：仿真收尾，写出 VCD 波形
  } // 用例定义结束
} // FibonacciTest 类定义结束

// 程序 2：对 10 个数做快速排序，期望内存地址 4、8、…、40 处依次是 0～9
// 程序源码（lab1/csrc/quicksort.c）：数组初值 {6,2,4,5,3,1,0,9,7,8}，
// 递归快排后把排好的 10 个数依次写到地址 4,8,...,40。
// 它比 fib 更重访存（数组读写、指针运算）和比较分支（带符号大小比较）。
class QuicksortTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类 2：结构与 FibonacciTest 相同，只换程序和检查方式
  behavior of "Single Cycle CPU" // 声明用例描述的是“单周期 CPU”的行为
  it should "quicksort 10 numbers" in { // 用例标题：对 10 个数做快速排序
    test(new TestTopModule("quicksort.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 实例化测试顶层并加载 quicksort 程序；c 是顶层句柄
      // 先让 CPU 跑足够长的时间完成排序（同上，循环里 poke 调试地址防超时）
      for (i <- 1 to 50) { // 50 段长跑，段间 poke 防超时（同 FibonacciTest）
        c.clock.step(1000) // 每段 1000 个默认周期，合计 50000 周期、约 12500 条 CPU 指令，足够快排 10 个数并把结果写回内存
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释：避免超时）——只为重置超时计数，数据不检查
      } // 长跑结束：排序完成，结果已写到地址 4～40，程序停在死循环里
      // 逐个读内存地址 4、8、…、40，期望排好序的结果依次为 0、1、…、9
      for (i <- 1 to 10) { // 检查循环 10 轮：i 从 1 到 10，对应数组的 10 个元素（quicksort.c 里 for (i=1;i<=10;++i) 写 *(int *)(i*4)=nums[i-1]，测试与之镜像）
        c.io.mem_debug_read_address.poke((4 * i).U) // 调试读地址 = 4*i：i=1 读地址 4，i=2 读地址 8，……i=10 读地址 40；乘 4 是因为每个 int 占 4 字节、按字对齐存放
        c.clock.step() // 推进 1 个默认周期等同步读数据出来（内存调试读是同步的，每换一个地址都要等一拍）
        c.io.mem_debug_read_data.expect((i - 1).U) // ★断言第 i 个位置应为 i-1：地址 4 应为 0、地址 8 应为 1、……地址 40 应为 9；10 个数全部对上才证明排序结果正确且写回位置正确
      } // 10 个结果检查完毕
    } // test 花括号结束：仿真收尾，写出 VCD 波形
  } // 用例定义结束
} // QuicksortTest 类定义结束

// 程序 3：字节存储测试，验证 sb（存字节）的字节选通是否正确：
// 只改目标字节、其余字节保持不变，再用 lw 把整字读回检查。
// 程序源码（lab1/csrc/sb.S）逐条如下（寄存器别名：a0=x10，t0=x5，
// t1=x6，s2=x18，ra=x1）：
//   li a0, 0x4          ; a0 = 4，目标内存地址
//   li t0, 0xDEADBEEF   ; t0 = 0xDEADBEEF（汇编器展开为 lui+addi 两条）
//   sb t0, 0(a0)        ; 把 t0 的低字节 0xEF 存到地址 4（只写字节 0）
//   lw t1, 0(a0)        ; 整字读回 t1：内存原为 0，只改了字节 0，所以 t1=0x000000EF
//   li s2, 0x15         ; s2 = 0x15
//   sb s2, 1(a0)        ; 把 0x15 存到地址 5（字的字节 1），字节 0 的 0xEF 不受影响
//   lw ra, 0(a0)        ; 整字读回 ra：字节 1=0x15、字节 0=0xEF，所以 ra=0x000015EF
//   loop: j loop        ; 死循环停住，寄存器值保持不变供测试检查
// 内存按小端组织：地址 4 是字的最低字节（字节 0），地址 5 是字节 1。
class ByteAccessTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类 3：字节访问测试
  behavior of "Single Cycle CPU" // 声明用例描述的是“单周期 CPU”的行为
  it should "store and load single byte" in { // 用例标题：存储并加载单个字节（实际是 sb 存字节 + lw 读整字验证）
    test(new TestTopModule("sb.asmbin")).withAnnotations(TestAnnotations.annos) { c => // 实例化测试顶层并加载 sb 程序；c 是顶层句柄。本用例查寄存器而非内存
      // 让 CPU 跑 500 个测试时钟完成程序（循环里 poke 调试地址防超时）
      for (i <- 1 to 500) { // 循环 500 轮：sb 程序只有 8 条有效指令加 1 条死循环跳转（li t0 展开为 2 条），不需要 fib/quicksort 那么长的运行时间
        c.clock.step() // 每轮推进 1 个默认周期，合计 500 周期、约 125 条 CPU 指令，足够加载程序（9 个指令字加 3 条补的 NOP）并执行完 8 条有效指令进入死循环
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout（原注释：避免超时）——逐周期 poke 调试地址防超时；本用例最后查的是寄存器，这个内存调试地址纯粹是陪跑
      } // 500 周期跑完：程序已执行完两条 sb 和两条 lw，停在 j loop 死循环里，寄存器值冻结
      // 读 x5，期望 0xDEADBEEF（t0 里 li 装入的完整常数，验证 lui+addi 构造 32 位常数正确）
      c.io.regs_debug_read_address.poke(5.U) // 调试读寄存器编号 poke 为 5：即 t0，程序用 li 把 0xDEADBEEF 装进了它
      c.io.regs_debug_read_data.expect(0xDEADBEEFL.U) // ★断言 x5=0xDEADBEEF：证明 li 展开的 lui（装高 20 位）+ addi（补低 12 位，含符号修正）拼常数正确；末尾 L 是因为该值超过 Scala Int 上限
      // 读 x6，期望 0xEF（t1：第一次 sb 后 lw 读回的整字，只有字节 0 被写成 0xEF）
      c.io.regs_debug_read_address.poke(6.U) // 调试读编号 poke 为 6：即 t1，第一次 lw 的目标寄存器
      c.io.regs_debug_read_data.expect(0xEF.U) // ★断言 x6=0x000000EF：sb 只写了 t0 的低字节 0xEF 到地址 4，其余 3 字节保持内存初值 0，lw 整字读回就是 0xEF；若字节选通错写成整字，这里会读到 0xDEADBEEF
      // 读 x1，期望 0x15EF（ra：第二次 sb 后 lw 读回的整字，字节 1=0x15、字节 0=0xEF）
      c.io.regs_debug_read_address.poke(1.U) // 调试读编号 poke 为 1：即 ra，第二次 lw 的目标寄存器（这里借用 ra 当普通寄存器，与返回地址无关）
      c.io.regs_debug_read_data.expect(0x15EF.U) // ★断言 x1=0x000015EF：第二次 sb 把 0x15 写进字节 1 且没破坏字节 0 的 0xEF，小端拼成 0x15EF；这证明 sb 的字节选通位置（地址低 2 位选字节）和数据移位都正确
      // 注意：寄存器堆是异步读，poke 读地址后不用等时钟沿就能直接 expect
      // （与上面查内存必须 step 一拍形成对照，老师爱问，见文件头问答。）
    } // test 花括号结束：仿真收尾，写出 VCD 波形
  } // 用例定义结束
} // ByteAccessTest 类定义结束
