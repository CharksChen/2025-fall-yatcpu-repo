// Copyright 2022 hrpccs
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
文件头总览（验收先讲这段）：
[文件角色] 这是 CLINT 加 CSR 的单元测试：不用完整 CPU，而是搭一个测试顶层把真实的
CLINT 和 CSR 模块互连，用 poke 人为注入指令、PC、中断请求和 CSR 写操作，用 expect
检查组合输出和时钟沿后写入的寄存器值。poke 等于给输入引脚加激励，expect 等于断言
输出等于期望值，clock.step 等于推进一个时钟周期（寄存器在这一步提交新值）。
[测什么] 第一组硬件中断：顺序指令遇 Timer 中断、mret 返回、跳转指令遇 UART 中断、
mret 返回、同拍关 MIE 不响应；第二组同步 trap：ecall 和 ebreak 的 mepc、mcause
及 mret 恢复。先配置 mstatus/mtvec，再注入中断或环境指令，检查 interrupt_assert、
跳转入口、mepc、mcause、mstatus，最后 mret 恢复执行。
[关键数值] mtvec 配 0x1144 作处理程序入口；mstatus 配 0x1888（bit3 MIE 等于 1、
bit7 MPIE 等于 1，另有 bit11、bit12 等 MPP 相关位为 1）；进 trap 后应变 0x1880
（只清 MIE）；mret 后应恢复 0x1888。

[验收问题速答]
1. 为什么有些 expect 在 clock.step 之前、有些在之后？答：interrupt_assert 和
handler 地址是 CLINT 组合输出，poke 后立刻可查；mepc/mcause/mstatus 是 CSR
寄存器，必须等 step 的时钟沿直写提交后才能用 debug 口读到新值。
2. 同拍关 MIE 那组为什么不 step 就 expect？答：要证明的正是组合转发——本拍写
mstatus 清 MIE 的新值被 CLINT 同拍看到，assert 立刻为假，不等寄存器更新。
3. 这个测试没测什么？答：没测完整 CPU 取指跳转、没测 Timer 真实产生请求、
没测 mie/mscratch/cycles，也没测 MIE 关闭时 ecall 仍 trap 的情况。
*/
package riscv.singlecycle // 测试属于 riscv.singlecycle 包，与单周期 CPU 测试同包

import chisel3._ // 引入 Chisel 基础构件：Module、Bundle、UInt/Bool 字面量后缀.U/.B
import chiseltest._ // 引入 chiseltest 测试框架：test、poke、expect、clock.step 都来自这里
import org.scalatest.flatspec.AnyFlatSpec // 引入 ScalaTest 的 FlatSpec 风格：behavior of 加 it should 写用例
import riscv.{Parameters, TestAnnotations} // 引入全局参数（位宽）和测试注解（仿真后端配置）
import riscv.core.{ALUOp1Source, ALUOp2Source, CLINT, CSR, CSRRegister, InstructionDecode, InstructionsNop, InstructionsRet, InstructionsEnv} // 引入被测模块 CLINT、CSR、CSR 地址表和指令编码表；ALUOp1Source、ALUOp2Source、InstructionDecode 本文件实际未用，是骨架保留的 import
import riscv.core.InterruptCode // 引入中断请求常量表：None 等于 0、Timer0 等于 1

// 用人为输入模拟 CPU，直接互连真实 CLINT 和 CSR 模块。
// 这个顶层把两个被测模块的端口引出来，测试代码扮演"流水线加外设"的角色。
class CLINTCSRTestTopModule extends Module { // 测试顶层模块，extends Module 自带 clock/reset 供 chiseltest 驱动
val io = IO( new Bundle{ // io 端口包；注意这里括号和空格是骨架原写法
val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入，12 位：测试读 CSR 寄存器的 debug 地址
val csr_regs_write_address = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入，12 位：模拟 CSR 写指令的目标地址
val csr_regs_write_data = Input(UInt(Parameters.DataWidth)) // 输入，32 位：模拟 EX 算出的 CSR 新值
val csr_regs_write_enable = Input(Bool()) // 输入，1 位：模拟本拍是否有 CSR 写指令
val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth)) // 输入，32 位位图：模拟外设请求，bit0 等于 Timer、bit1 等于 UART
val instruction = Input(UInt(Parameters.DataWidth)) // 输入，32 位：模拟当前指令编码（nop、mret、ecall、ebreak）
val instruction_address = Input(UInt(Parameters.AddrWidth)) // 输入，32 位：模拟当前指令 PC
// 上面空一行是骨架原样，下方是跳转模拟信号
val jump_flag = Input(Bool()) // 输入，1 位：模拟当前指令是否发生普通跳转
val jump_address = Input(UInt(Parameters.AddrWidth)) // 输入，32 位：模拟普通跳转目标地址
// 上面空一行是骨架原样，下方是引出的观察输出
val interrupt_assert = Output(Bool()) // 输出，1 位：引出 CLINT 的 trap/mret 跳转指示供 expect
val interrupt_handler_address = Output(UInt(Parameters.DataWidth)) // 输出，32 位：引出 CLINT 给出的跳转目标（mtvec 或 mepc）供 expect
val csr_regs_read_data = Output(UInt(Parameters.DataWidth)) // 输出，32 位：引出 CSR 普通读口（本测试实际没 expect 它，检查都走 debug 口）
val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出，32 位：引出 CSR debug 读数据，检查 mepc/mcause/mstatus 都靠它
}) // io 端口包定义结束
val csr_regs = Module(new CSR) // 实例化真实 CSR 模块，名字 csr_regs
val clint = Module(new CLINT) // 实例化真实 CLINT 模块，名字 clint

clint.io.instruction := io.instruction // 把测试注入的指令编码直连给 CLINT（:= 在这里是连线）
clint.io.instruction_address := io.instruction_address // 把测试注入的当前 PC 直连给 CLINT
clint.io.interrupt_flag := io.interrupt_flag // 把测试注入的中断请求位图直连给 CLINT
clint.io.jump_flag := io.jump_flag // 把测试注入的跳转标志直连给 CLINT
clint.io.jump_address := io.jump_address // 把测试注入的跳转目标直连给 CLINT
// 上面空一行是骨架原样，下方把 CLINT 输出引出到顶层
io.interrupt_handler_address := clint.io.interrupt_handler_address // 引出 CLINT 跳转目标供测试 expect
io.interrupt_assert := clint.io.interrupt_assert // 引出 CLINT 跳转指示供测试 expect
io.csr_regs_read_data := csr_regs.io.reg_read_data // 引出 CSR 普通读口数据（本测试未检查它）
csr_regs.io.reg_write_address_id := io.csr_regs_write_address // 把测试的 CSR 写地址送 CSR 的写地址口
csr_regs.io.debug_reg_read_address := io.csr_regs_debug_read_address // 把测试的 debug 读地址送 CSR 的 debug 口
csr_regs.io.reg_write_data_ex := io.csr_regs_write_data // 把测试的写数据送 CSR，扮演 EX 算出的新值
csr_regs.io.reg_write_enable_id := io.csr_regs_write_enable // 把测试的写使能送 CSR
csr_regs.io.reg_read_address_id := io.csr_regs_write_address // CSR 普通读地址也接同一个写地址（模拟同一条 CSR 指令读写同址，读旧值写新值）
io.csr_regs_debug_read_data := csr_regs.io.debug_reg_read_data // 引出 CSR debug 读数据供测试 expect
// 上面空一行是骨架原样，下方是两模块互连的关键一行
csr_regs.io.clint_access_bundle <> clint.io.csr_bundle // 【老师可能指着问】 <> 是 Bundle 整体连接：CSR 侧已 Flipped，方向正好与 CLINT 侧互补，一行接通状态转发和直写共 8 个信号；这正是真实 CPU 里的接法

} // 测试顶层模块结束

class CLINTCSRTest extends AnyFlatSpec with ChiselScalatestTester{ // 测试类：AnyFlatSpec 提供 it should 语法，ChiselScalatestTester 提供 test 方法
behavior of "CLINTCSRTest of Single Cycle CPU" // 声明被测对象名称，出现在测试报告里
// 硬件中断测试：顺序指令、跳转指令、mret、同拍关闭 MIE。
it should "handle external interrupt" in { // 第一个用例：处理外部（硬件）中断
test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c => // 启动仿真，c 是被测顶层的句柄；withAnnotations 指定仿真后端等配置
// 上面空一行是骨架原样；先把输入置到安全初值，避免未 poke 的信号是随机值
c.io.jump_flag.poke(false.B) // poke 跳转标志为假：当前指令不跳转（false.B 是布尔常量假）
c.io.csr_regs_write_enable.poke(false.B) // poke CSR 写使能为假：先不写 CSR
c.io.interrupt_flag.poke(0.U) // poke 中断请求为 0：无外设请求
c.clock.step() // 推进 1 个时钟周期，让复位后的状态稳定（寄存器初值均为 0）
c.io.csr_regs_write_enable.poke(true.B) // 打开 CSR 写使能，准备配置 mtvec（true.B 是布尔常量真）
c.io.csr_regs_write_address.poke(CSRRegister.MTVEC) // 写地址选 mtvec（0x305）
c.io.csr_regs_write_data.poke(0x1144L.U) // 写数据 0x1144：约定处理程序入口地址；L 后缀是 Long 字面量
c.clock.step() // 时钟沿把 0x1144 提交进 mtvec 寄存器；注意写使能还开着，下一步换地址继续写
c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS) // 写地址换成 mstatus（0x300）
c.io.csr_regs_write_data.poke(0x1888L.U) // 【老师可能指着问】 写数据 0x1888：bit3 MIE 等于 1 开中断、bit7 MPIE 等于 1、bit11 和 bit12 为 1（MPP 等字段）；为什么是 0x1888：二进制 0001 1000 1000 1000，关键看 bit7 和 bit3 都是 1
c.clock.step() // 时钟沿把 0x1888 提交进 mstatus，中断总开关打开
c.io.csr_regs_write_enable.poke(false.B) // 关 CSR 写使能：配置完成，后面只注入中断不再写 CSR
// 上面两个空行是骨架原样；配置阶段结束，进入顺序指令中断场景

// PC 等于 0x1900 顺序执行，按实验要求保存下一 PC 等于 0x1904。
// handle interrupt when not jumping（不跳转时处理中断）
c.io.jump_flag.poke(false.B) // 当前指令不跳转，返回点应是 PC 加 4
c.io.instruction_address.poke(0x1900L.U) // 当前 PC 等于 0x1900
c.io.instruction.poke(InstructionsNop.nop) // 当前指令是 nop（0x00000013，空操作）：证明普通指令执行中也能被硬件中断打断
c.io.interrupt_flag.poke(InterruptCode.Timer0) // 注入 Timer 请求：flag 等于 1，即 bit0 为 1
// 上面空一行是骨架原样；下面两个 expect 不 step，因为 CLINT 输出是组合逻辑
c.io.interrupt_assert.expect(true.B) // 【老师可能指着问】 expect 组合输出立刻为真：flag 非零且 MIE 等于 1，CLINT 本拍就决定响应，不等时钟沿
c.io.interrupt_handler_address.expect(0x1144L.U) // expect 跳转目标等于 mtvec 的 0x1144：下拍 PC 应去处理程序入口
c.clock.step() // 推进时钟沿：CSR 直写提交，mepc、mcause、mstatus 三个寄存器更新
c.io.interrupt_flag.poke(InterruptCode.None) // 撤掉 Timer 请求（flag 等于 0），模拟外设请求已被响应；不撤的话后面 mret 场景会被中断分支抢先
c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC) // debug 读地址选 mepc（0x341）
c.io.csr_regs_debug_read_data.expect(0x1904L.U) // 【老师可能指着问】 expect mepc 等于 0x1904 等于 PC 0x1900 加 4：顺序指令先执行完，返回点是下一条，证明 mepc 存下一 PC
c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE) // debug 读地址换 mcause（0x342）
c.io.csr_regs_debug_read_data.expect(0x80000007L.U) // expect mcause 等于 0x80000007：最高位 1 等于异步中断，原因 7 等于机器定时器中断，证明 flag bit0 映射正确
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址换 mstatus（0x300）
c.io.csr_regs_debug_read_data.expect(0x1880L.U) // 【老师可能指着问】 expect mstatus 等于 0x1880：与 0x1888 相比只清了 bit3 MIE，bit7 MPIE 保持 1，证明进 trap 时 MPIE 保存原 MIE 且关中断防嵌套
// 上面空一行是骨架原样
c.clock.step(25) // 空转 25 个周期，模拟处理程序运行一段时间；期间指令仍是 nop、flag 为 0，什么都不应发生
// 上面空一行是骨架原样；进入 mret 返回场景
// mret 跳回 mepc，并通过 MPIE 恢复 MIE。
// mret from interrupt handler（从中断处理程序返回）
c.io.instruction.poke(InstructionsRet.mret) // 当前指令换成 mret（0x30200073）：处理程序末尾返回
c.io.interrupt_assert.expect(true.B) // expect 组合输出为真：mret 也要覆盖 PC，所以 assert 同样拉高
c.io.interrupt_handler_address.expect(0x1904L.U) // expect 跳转目标等于 mepc 的 0x1904：跳回被打断程序的下一条
c.clock.step() // 时钟沿提交直写：mstatus 的 MIE 恢复，mepc 和 mcause 原样写回
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址选 mstatus
c.io.csr_regs_debug_read_data.expect(0x1888L.U) // 【老师可能指着问】 expect mstatus 恢复 0x1888：MIE 由 MPIE 恢复为 1，证明 mret 恢复中断开关
// 上面空一行是骨架原样；进入跳转指令中断场景。注意此时 instruction 仍是 mret 没改回 nop，
// 但下一场景硬件中断分支优先级高于 mret，所以结果不受影响（测试写法的小瑕疵，见回报）
// 跳转指令遇中断时，返回点是跳转目标 0x1990 而不是 PC 加 4。
// handle interrupt when jumping（跳转时处理中断）
c.io.jump_flag.poke(true.B) // 当前指令发生普通跳转
c.io.jump_address.poke(0x1990L.U) // 跳转目标等于 0x1990
c.io.interrupt_flag.poke(2.U) // 注入 UART 请求：flag 等于 2，即 bit1 为 1（InterruptCode 里没有 UART 常量，所以直接写 2）
c.io.interrupt_assert.expect(true.B) // expect 组合输出为真：MIE 已恢复为 1，UART 请求被响应
c.io.interrupt_handler_address.expect(0x1144L.U) // expect 跳转目标仍是 mtvec 的 0x1144
c.clock.step() // 时钟沿提交直写：mepc、mcause、mstatus 更新
c.io.interrupt_flag.poke(InterruptCode.None) // 撤掉 UART 请求
c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC) // debug 读地址选 mepc
c.io.csr_regs_debug_read_data.expect(0x1990L.U) // 【老师可能指着问】 expect mepc 等于跳转目标 0x1990 而不是 PC 加 4：跳转指令已执行完，返回后应去目标处继续，证明 CLINT 按 jump_flag 选下一 PC
c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE) // debug 读地址换 mcause
c.io.csr_regs_debug_read_data.expect(0x8000000BL.U) // expect mcause 等于 0x8000000B：最高位 1 等于异步中断，原因 11 等于机器外部中断，证明 flag bit1 映射到 UART 原因码
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址换 mstatus
c.io.csr_regs_debug_read_data.expect(0x1880L.U) // expect mstatus 再次变 0x1880：MIE 清 0、MPIE 保持 1，与第一次进 trap 一致
// 上面空一行是骨架原样
c.clock.step(25) // 空转 25 周期模拟处理程序运行；注意 instruction 仍是 mret，这 25 拍里 mret 分支会反复把 MIE 恢复为 MPIE，所以 mstatus 其实已提前变回 0x1888（不影响下面 expect，但说明测试没有把指令切回 nop）
// 上面空一行是骨架原样
// mret from interrupt handler（从中断处理程序返回，第二次）
c.io.instruction.poke(InstructionsRet.mret) // 当前指令设为 mret（其实上一场景后一直是 mret，这里重复 poke 无害）
c.io.interrupt_assert.expect(true.B) // expect mret 覆盖 PC，assert 为真
c.io.interrupt_handler_address.expect(0x1990L.U) // expect 跳回 mepc 的 0x1990，即跳转目标处继续执行
c.clock.step() // 时钟沿提交 mstatus 恢复
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址选 mstatus
c.io.csr_regs_debug_read_data.expect(0x1888L.U) // 【老师可能指着问】 expect mstatus 恢复 0x1888，MIE 重新打开
c.io.instruction.poke(InstructionsNop.nop) // 指令切回 nop，为下一场景做准备（这次记得切了）
// 上面空一行是骨架原样；进入全场最关键的同拍关 MIE 场景
// 同拍关闭 MIE，CLINT 应观察有效新状态，不能响应中断。
// don't handle interrupt under certain situation（特定情况下不处理中断）
c.io.csr_regs_write_enable.poke(true.B) // 【老师可能指着问】 本拍有 CSR 写指令：模拟程序执行 csrrc 或 csrrw 关中断的这一拍
c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS) // 写地址是 mstatus
c.io.csr_regs_write_data.poke(0x1880L.U) // 写数据 0x1880：新 mstatus 的 MIE 等于 0；注意此刻寄存器里还是 0x1888（MIE 等于 1），新值要等时钟沿才提交
c.io.interrupt_flag.poke(1.U) // 同拍 Timer 请求到达：flag 等于 1
c.io.interrupt_assert.expect(false.B) // 【老师可能指着问】 不 step 就 expect assert 为假：证明 CSR 转发让 CLINT 同拍看到 MIE 已清 0 的新状态，若看旧值 0x1888 这里会误响应；这是转发逻辑存在的直接证据
} // 第一个用例的仿真块结束
} // 第一个用例结束
// 上面两个空行是骨架原样，分隔两个用例


// ecall 与 ebreak 是同步 trap，mcause 最高位不标记异步中断。
it should "handle environmental instructions" in { // 第二个用例：处理环境指令 ecall 和 ebreak
test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c => // 启动新的仿真实例，寄存器从复位值重新开始
val interrupt_entry = 0x1144L.U // Scala 局部常量：处理程序入口地址 0x1144，后面多处复用（这是测试代码的变量，不是硬件信号）
// 上面空一行是骨架原样；先配置 mstatus 和 mtvec，顺序与第一组相反，无所谓先后
c.io.jump_flag.poke(false.B) // 当前指令不跳转
c.io.csr_regs_write_enable.poke(true.B) // 打开 CSR 写使能准备配置
c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS) // 写地址选 mstatus（0x300）
c.io.csr_regs_write_data.poke(0x1888L.U) // write mstatus MIE = 1, MPIE = 1（写 mstatus，MIE 和 MPIE 均为 1）
c.clock.step() // 时钟沿把 0x1888 提交进 mstatus
c.io.csr_regs_write_address.poke(CSRRegister.MTVEC) // 写地址换 mtvec（0x305），写使能仍开着
c.io.csr_regs_write_data.poke(interrupt_entry) // write mtvec to 0x1144（把入口地址 0x1144 写进 mtvec）
c.clock.step() // 时钟沿把 0x1144 提交进 mtvec
c.io.csr_regs_write_enable.poke(false.B) // 关写使能，配置完成
// 上面空一行是骨架原样；进入 ecall 场景
// 教学测试期待 ecall 的 mepc 等于 PC 加 4，与标准 RISC-V 通常保存触发指令地址不同。
// ecall
c.io.instruction.poke(InstructionsEnv.ecall) // 当前指令是 ecall（0x00000073）：程序主动请求环境调用，同步 trap
c.io.instruction_address.poke(0x2000L.U) // ecall 所在 PC 等于 0x2000
c.io.interrupt_flag.poke(InterruptCode.None) // 无外设请求：证明 trap 纯由指令触发，与 flag 无关
c.clock.step() // poking ecall instruction at address 0x2000, expect CLINT to handle it（在 0x2000 注入 ecall 并推进时钟，期望 CLINT 处理它；注意这里先 step 再 expect，与第一组顺序相反，因为 ecall 指令还 poke 着，step 后组合输出仍然为真）
// 上面空一行是骨架原样
c.io.interrupt_assert.expect(true.B) // expect assert 为真：ecall 触发 trap 覆盖 PC（step 后指令仍是 ecall，所以组合输出保持为真）
c.io.interrupt_handler_address.expect(interrupt_entry) // expect 跳转目标等于 mtvec 的 0x1144
// 上面空一行是骨架原样；下面读寄存器检查 step 时已提交的直写结果
c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC) // debug 读地址选 mepc
c.io.csr_regs_debug_read_data.expect(0x2004L.U) // 【老师可能指着问】 expect mepc 等于 0x2004 等于 PC 0x2000 加 4：本实验教学简化，mret 后直接执行 ecall 下一条；标准 RISC-V 存 0x2000 本身
c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE) // debug 读地址换 mcause
c.io.csr_regs_debug_read_data.expect(0x0000_000BL.U) // ecall from M-mode（机器模式 ecall）；expect 原因 11 且最高位 0：与 UART 中断 0x8000000B 只差最高位，证明同步与异步靠最高位区分；下划线是 Scala 数字分隔符，不影响数值
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址换 mstatus
c.io.csr_regs_debug_read_data.expect(0x1880L.U) // expect mstatus 变 0x1880：ecall 进 trap 同样 MPIE 保存原 MIE、MIE 清 0
// 上面空一行是骨架原样；进入 ecall 的 mret 返回场景
// mret from ecall handler（从 ecall 处理程序返回）
c.io.instruction.poke(InstructionsRet.mret) // 当前指令换 mret
c.io.interrupt_assert.expect(true.B) // expect mret 覆盖 PC，assert 为真（组合输出，不 step 先查）
c.io.interrupt_handler_address.expect(0x2004L.U) // expect 跳回 mepc 的 0x2004，即 ecall 的下一条
c.clock.step() // 时钟沿提交 mstatus 恢复
c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS) // debug 读地址选 mstatus
c.io.csr_regs_debug_read_data.expect(0x1888L.U) // 【老师可能指着问】 expect mstatus 恢复 0x1888，MIE 由 MPIE 恢复为 1
// 上面空一行是骨架原样；进入 ebreak 场景
// ebreak 异常原因码为 3，测试期待返回地址 0x2008。
// ebreak
c.clock.step() // 先空转 1 拍；注意此时 instruction 仍是 mret，这一拍 mret 分支又直写一次（MIE 保持恢复值、mepc 不变），无副作用
c.io.instruction.poke(InstructionsEnv.ebreak) // 当前指令换 ebreak（0x00100073）：断点异常，同步 trap
c.io.instruction_address.poke(0x2004L.U) // ebreak 所在 PC 等于 0x2004（正好是 ecall 返回后继续执行的那条）
c.clock.step() // 推进时钟沿，提交 ebreak 的直写结果（先 step 后 expect，理由同 ecall）
// 上面空一行是骨架原样
c.io.interrupt_assert.expect(true.B) // expect assert 为真：ebreak 触发 trap（指令仍 poke 着，组合输出保持）
c.io.interrupt_handler_address.expect(interrupt_entry) // expect 跳转目标等于 mtvec 的 0x1144，与 ecall 共用入口
c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC) // debug 读地址选 mepc
c.io.csr_regs_debug_read_data.expect(0x2008L.U) // expect mepc 等于 0x2008 等于 PC 0x2004 加 4，同样是教学简化的下一条地址
c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE) // debug 读地址换 mcause
c.io.csr_regs_debug_read_data.expect(0x0000_0003L.U) // breakpoint（断点）；expect 原因 3 且最高位 0，证明 ebreak 与 ecall 靠原因码区分、与硬件中断靠最高位区分
} // 第二个用例的仿真块结束；注意 ebreak 后没有再测 mret 和 mstatus，覆盖到此为止
} // 第二个用例结束

} // CLINTCSRTest 测试类结束
