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
文件头总览（验收先讲这段）：
[模块角色] CLINT（Core Local Interrupt Controller，核本地中断控制器）是 lab2 的"大脑"：
纯组合逻辑，没有自己的寄存器。它每拍看外设中断请求、当前指令、当前 PC、普通跳转结果和
CSR 有效状态，决定本拍是否陷入（trap）或返回（mret），并算好要直写进 CSR 的三个新值。
注意它不是 Timer：Timer 负责"到点发请求"，CLINT 负责"要不要响应、跳到哪、保存什么"。
[输入（大白话）] interrupt_flag 是外设请求位图（bit0 等于 Timer、bit1 等于 UART）；
instruction 和 instruction_address 是当前指令及其 PC；jump_flag 和 jump_address 是当前
指令的普通跳转结果；csr_bundle 送来 CSR 转发后的有效状态（mstatus、mepc、mcause、mtvec）。
[输出（大白话）] interrupt_assert 等于 1 表示"下拍 PC 改走 interrupt_handler_address"；
csr_bundle 的三个 write_data 加 direct_write_enable 告诉 CSR 本拍时钟沿直写这三个寄存器。
[邻居连接] 上游接 Timer 和 UART 的 signal_interrupt（板级 Top 里 Cat 拼成 flag）、
取指/译码/执行送来的指令与跳转信息、CSR 送来的有效状态；下游控制取指阶段的 PC 选择，
并直写 CSR。五种情况按优先级从高到低：硬件中断、ecall/ebreak、mret、默认不动作。

[验收问题速答]
1. 为什么当前指令先执行完才响应硬件中断？答：单周期 CPU 本拍指令已在执行，mepc 保存的是
"下一条 PC"（顺序时 PC 加 4、跳转时跳转目标），处理完从下一条继续，不重复也不丢失。
2. mcause 最高位表示什么？答：1 表示异步中断（外设触发，Timer 是 0x80000007、UART 是
0x8000000B），0 表示同步异常（ecall 是 0x0000000B、ebreak 是 0x00000003）。
3. 进 trap 时 mstatus 怎么变？答：MPIE（bit7）保存原 MIE，MIE（bit3）清 0，处理程序
期间不再被新中断打断（防嵌套）；mret 时 MIE 恢复为 MPIE。
4. ecall 的 mepc 为什么是 PC 加 4 而不是 ecall 本身地址？答：本实验教学简化，返回后直接
执行 ecall 的下一条；标准 RISC-V 通常保存触发指令地址，由处理程序决定是否跳过。
*/
package riscv.core // 本文件属于 riscv.core 包，与 CSR、译码、取指等核心模块同包

import chisel3._ // 引入 Chisel 基础构件：Module、Bundle、when/elsewhen/otherwise、Mux、Cat 所需的 UInt/Bool 等
import chisel3.util.{Cat, MuxLookup} // 只引入工具库的 Cat（位拼接，本文件拼 mstatus 用）和 MuxLookup（本文件实际未用到，是骨架保留的 import，不影响编译）
import riscv.Parameters // 引入全局参数：DataWidth/AddrWidth/InstructionWidth 均为 32 位，InterruptFlagWidth 为 32 位

// 输入中断类型编码（教学项目定义），不是 mcause 的完整编码。
// 注意：骨架注释里曾出现 InterruptStatus.None 这个名字，本文件里并不存在，实际对象叫
// InterruptCode；照骨架抄会编译不过。flag 本质是位图（每位一个中断源），下面三个值只是
// 测试和代码里用的便利常量。
object InterruptCode { // object 是单例常量表，不生成硬件；这里定义 interrupt_flag 的几个常用取值
val None = 0x0.U(8.W) // None 等于 0（8 位宽）：没有任何外设请求；CLINT 里用 flag 不等于 None 判断"有请求"
val Timer0 = 0x1.U(8.W) // Timer0 等于 1（8 位宽）：只有 bit0 为 1，即 Timer 请求；与板级 Cat(uart, timer) 拼出的 bit0 等于 Timer 对应
val Ret = 0xFF.U(8.W) // Ret 等于 0xFF（8 位宽）：骨架预留常量，本文件和测试实际都没有使用它（mret 靠指令编码识别，不靠 flag）
} // InterruptCode 常量表结束

object InterruptEntry { // 另一个骨架预留常量表，同样不生成硬件
val Timer0 = 0x4.U(8.W) // Timer0 入口编号等于 4（8 位宽）：本文件实际未使用，trap 入口统一取 mtvec，不做向量表偏移
} // InterruptEntry 常量表结束


// Bundle 按 CLINT 视角定义信号方向；CSR 侧用 Flipped 反转方向。
// 也就是说：这里标 Input 的，是 CLINT 读入的 CSR 状态；标 Output 的，是 CLINT 写出的直写数据。
// CSR 那边 Flipped 后正好反过来，两边用 <> 一接就对上。
class CSRDirectAccessBundle extends Bundle { // 定义 CLINT 与 CSR 之间的专用接口包；extends Bundle 表示一组打包的信号
// 输入 CSR 有效状态（已经过 CSR 转发，是本拍将生效的值），bit3 用于判断全局中断是否允许。
val mstatus = Input(UInt(Parameters.DataWidth)) // 输入，32 位：有效 mstatus；CLINT 读它的 bit3（MIE）做决策，并以它为底拼出新 mstatus
val mepc = Input(UInt(Parameters.DataWidth)) // 输入，32 位：有效 mepc；mret 时作为跳回目标，并原样写回
val mcause = Input(UInt(Parameters.DataWidth)) // 输入，32 位：有效 mcause；mret 和默认分支时原样写回（不改原因记录）
val mtvec = Input(UInt(Parameters.DataWidth)) // 输入，32 位：有效 mtvec；trap 时作为处理程序入口地址输出

// trap 或 mret 时准备写入的 mstatus 新值（下面三个都是 CLINT 算好、等时钟沿由 CSR 直写）。
val mstatus_write_data= Output(UInt(Parameters.DataWidth)) // 输出，32 位：待直写的 mstatus 新值
val mepc_write_data= Output(UInt(Parameters.DataWidth)) // 输出，32 位：待直写的 mepc 新值（返回地址）
val mcause_write_data= Output(UInt(Parameters.DataWidth)) // 输出，32 位：待直写的 mcause 新值（原因码）

val direct_write_enable = Output(Bool()) // 输出，1 位：直写使能；等于 1 时 CSR 在时钟沿同时写入上面三个寄存器，等于 0 时三个 write_data 被忽略
} // CSRDirectAccessBundle 接口包定义结束

// Core Local Interrupt Controller（核本地中断控制器）
class CLINT extends Module { // CLINT 模块本体；extends Module 自带隐含 clock/reset，但本模块纯组合逻辑，实际上不用时钟
val io = IO(new Bundle { // io 是对外端口包
// Interrupt signals from peripherals（来自外设的中断信号）
// 外设送来的请求；请求存在并不保证 CPU 最终接纳中断（还要看 MIE 是否打开）。
val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth)) // 输入，32 位位图：bit0 等于 Timer 请求、bit1 等于 UART 请求（板级 Top 用 Cat(uart.signal_interrupt, timer.signal_interrupt) 拼接，Cat 先写的在高位，所以 Timer 落在 bit0）；其余位本实验不用

val instruction = Input(UInt(Parameters.InstructionWidth)) // 输入，32 位：当前正在执行的指令编码，用来识别 ecall（0x00000073）、ebreak（0x00100073）、mret（0x30200073）
val instruction_address = Input(UInt(Parameters.AddrWidth)) // 输入，32 位：当前指令的 PC（注意与下方同名的局部 val 区分：io.instruction_address 是当前 PC，局部 instruction_address 是下一 PC）

// 当前指令执行跳转时，硬件中断的返回 PC 应选跳转目标而非 PC 加 4。
val jump_flag = Input(Bool()) // 输入，1 位：当前指令本拍是否发生普通跳转（分支成立或 jal/jalr）
val jump_address = Input(UInt(Parameters.AddrWidth)) // 输入，32 位：普通跳转的目标地址，jump_flag 为 1 时有效

val interrupt_handler_address = Output(UInt(Parameters.AddrWidth)) // 输出，32 位：trap 时等于 mtvec、mret 时等于 mepc、默认时等于 0；只在 interrupt_assert 为 1 时被取指阶段采用
// 通知 IF 下个周期选择 interrupt_handler_address（覆盖普通 PC 加 4 或普通跳转结果）。
val interrupt_assert = Output(Bool()) // 输出，1 位：等于 1 表示本拍发生 trap 或 mret，下拍 PC 改走 interrupt_handler_address

val csr_bundle = new CSRDirectAccessBundle // 与 CSR 的接口包；这里不加 Flipped，因为 Bundle 本来就按 CLINT 视角定义方向
}) // io 端口包定义结束
// 读取 MIE 总中断使能位；本拍关闭 MIE 必须能及时阻止硬件中断（靠 CSR 转发，见 CSR.scala）。
val interrupt_enable = io.csr_bundle.mstatus(3) // 取有效 mstatus 的 bit3 即 MIE，1 位信号：等于 1 允许响应硬件中断，等于 0 屏蔽；注意 ecall/ebreak/mret 不受它限制，因为它们是同步事件、不是外设请求
// 局部 instruction_address 是正常执行完本指令后的下一 PC；若跳转就取 jump_address，否则 PC 加 4。
// 这正是"当前指令先执行完"的体现：返回点永远是下一条要执行的指令地址。
val instruction_address = Mux( // 局部 val（与 io.instruction_address 同名但不同信号）：Mux(条件, 真值, 假值) 组合选择下一 PC
io.jump_flag, // 条件：当前指令是否跳转
io.jump_address, // 跳转时下一 PC 等于跳转目标（追问：为什么不能存 PC 加 4？答：跳转指令已经执行，返回后应去目标处继续，存 PC 加 4 会把程序带回错误路径）
io.instruction_address + 4.U, // 不跳转时下一 PC 等于当前 PC 加 4（每条指令 4 字节，顺序执行）；4.U 是无符号常量 4
) // 下一 PC 选择 Mux 结束；尾随逗号是 Scala 允许的写法
// 实验留白原题面：分情况考虑硬件中断、ecall/ebreak、mret、默认输出；每条分支需完整驱动输出。
// 实验规定 ecall 时 mepc 等于 PC 加 4，这是教学简化。
// lab2(CLINTCSR) 标记：下面 when/elsewhen/otherwise 五种情况（实际四条分支）是学生补全部分。
// 优先级由 when 到 elsewhen 到 otherwise 的顺序决定，排在前面的先判、先赢：
// 硬件中断最高，其次 ecall/ebreak，再次 mret，最后默认。每条分支都必须给全部 6 个输出
// （三个 write_data、direct_write_enable、interrupt_assert、interrupt_handler_address）
// 赋值，漏一个 Chisel 会报未初始化（组合逻辑不允许悬空输出）。

// 【我补全的部分·验收重点】 情况一：硬件中断（外设异步请求）。
// 条件两个都要成立：flag 非零（有请求）且 MIE 等于 1（总开关打开）。
// 追问：MIE 等于 0 时请求会丢吗？答：本拍不响应；Timer 的 signal_interrupt 会持续若干拍，
// 若期间 MIE 打开仍能响应；若请求消失则本次中断被屏蔽，这正是关中断的语义。
// 追问：硬件中断和 ecall 同拍谁赢？答：硬件中断分支排前面，先响应中断；此时 mepc 存下一
// PC，ecall 本身已被越过（教学实现未做更细的仲裁，验收时如实说明）。
when(io.interrupt_flag =/= InterruptCode.None && interrupt_enable) { // 【我补全的部分·验收重点】 flag 不等于 0（=/= 是 Chisel 硬件不相等比较）且 MIE 等于 1 时进入硬件中断分支
io.csr_bundle.mstatus_write_data := Cat( // 【我补全的部分·验收重点】 拼新 mstatus：Cat 是位拼接，先写的在高位；目标是 MPIE（bit7）保存原 MIE、MIE（bit3）清 0、其余位不变
io.csr_bundle.mstatus(31, 8), // 【我补全的部分·验收重点】 高 24 位原样保留（bit31 到 bit8，含 MPP 等本实验不改的字段）
io.csr_bundle.mstatus(3), // 【我补全的部分·验收重点】 这一位落在 bit7 即 MPIE：写入原 MIE 的值，记住"进 trap 前中断是开还是关"，mret 时靠它恢复
io.csr_bundle.mstatus(6, 4), // 【我补全的部分·验收重点】 bit6 到 bit4 原样保留
0.U(1.W), // 【我补全的部分·验收重点】 这一位落在 bit3 即 MIE：写 0 关中断，处理程序期间不再响应新中断、防嵌套（0.U(1.W) 是 1 位宽的常量 0，位宽必须写对否则 Cat 总宽不等于 32）
io.csr_bundle.mstatus(2, 0) // 【我补全的部分·验收重点】 低 3 位原样保留；五段宽度 24 加 1 加 3 加 1 加 3 等于 32，正好拼满
) // 【我补全的部分·验收重点】 新 mstatus 拼接结束；例：原 0x1888（MIE 等于 1、MPIE 等于 1）变 0x1880（MIE 清 0、MPIE 保持 1）
io.csr_bundle.mepc_write_data := instruction_address // 【我补全的部分·验收重点】 mepc 存下一 PC（局部 instruction_address：跳转取目标、顺序取 PC 加 4），处理完从这里继续；注意用的是局部 val 不是 io.instruction_address 当前 PC
io.csr_bundle.mcause_write_data := Mux(io.interrupt_flag(0), 0x80000007L.U, 0x8000000BL.U) // 【我补全的部分·验收重点】 mcause 原因码：flag bit0 等于 1（Timer）写 0x80000007（最高位 1 等于异步中断，原因 7 等于机器定时器中断）；否则写 0x8000000B（原因 11 等于机器外部中断，这里对应 UART）；L 后缀是因为数值超过 Scala Int 范围要用 Long 字面量；两个源同时来时 bit0 先判、Timer 优先
io.csr_bundle.direct_write_enable := true.B // 【我补全的部分·验收重点】 拉高直写使能：时钟沿 CSR 同时写入 mstatus、mepc、mcause（true.B 是 Chisel 布尔常量真）
io.interrupt_assert := true.B // 【我补全的部分·验收重点】 通知取指：下拍 PC 改走 handler 地址，覆盖普通顺序或跳转结果
io.interrupt_handler_address := io.csr_bundle.mtvec // 【我补全的部分·验收重点】 跳转目标等于有效 mtvec（处理程序入口，含本拍转发的新值）
} // 【我补全的部分·验收重点】 硬件中断分支结束
// 【我补全的部分·验收重点】 情况二和三：ecall 与 ebreak（同步 trap，由指令本身触发）。
// 与硬件中断的区别：不看 MIE（关中断也照样 trap，因为是程序主动执行的指令）、
// mcause 最高位为 0。本实验把两者合在一条分支里，只在 mcause 上用 Mux 区分。
.elsewhen(io.instruction === InstructionsEnv.ebreak || io.instruction === InstructionsEnv.ecall) { // 【我补全的部分·验收重点】 当前指令是 ebreak（0x00100073）或 ecall（0x00000073）时进入；=== 是硬件相等比较，|| 是硬件或；InstructionsEnv 是译码文件里定义的环境指令编码表
io.csr_bundle.mstatus_write_data := Cat( // 【我补全的部分·验收重点】 新 mstatus 拼法与硬件中断完全相同：MPIE 保存原 MIE、MIE 清 0
io.csr_bundle.mstatus(31, 8), // 【我补全的部分·验收重点】 高 24 位原样保留
io.csr_bundle.mstatus(3), // 【我补全的部分·验收重点】 原 MIE 写入 bit7 即 MPIE，保存进 trap 前的开关状态
io.csr_bundle.mstatus(6, 4), // 【我补全的部分·验收重点】 bit6 到 bit4 原样保留
0.U(1.W), // 【我补全的部分·验收重点】 bit3 即 MIE 写 0，处理程序期间关中断
io.csr_bundle.mstatus(2, 0) // 【我补全的部分·验收重点】 低 3 位原样保留；总宽仍是 32
) // 【我补全的部分·验收重点】 新 mstatus 拼接结束
io.csr_bundle.mepc_write_data := instruction_address // 【我补全的部分·验收重点】 mepc 存下一 PC：顺序执行时即 PC 加 4（本实验教学简化，标准 RISC-V 存触发指令本身地址）；细节：这里复用了局部 instruction_address，若 jump_flag 恰为 1 会存跳转目标，但 ecall/ebreak 本身不产生跳转，正常情况下 jump_flag 为 0，所以实际等于 PC 加 4
io.csr_bundle.mcause_write_data := Mux( // 【我补全的部分·验收重点】 mcause 用 Mux 按指令区分原因码，最高位均为 0 表示同步异常
io.instruction === InstructionsEnv.ecall, // 【我补全的部分·验收重点】 条件：当前指令是否为 ecall
0x0000000BL.U, // 【我补全的部分·验收重点】 ecall 写 0x0000000B：原因 11 等于机器模式环境调用（注意与 UART 中断 0x8000000B 只差最高位）
0x00000003L.U // 【我补全的部分·验收重点】 否则是 ebreak，写 0x00000003：原因 3 等于断点异常
) // 【我补全的部分·验收重点】 mcause 选择 Mux 结束
io.csr_bundle.direct_write_enable := true.B // 【我补全的部分·验收重点】 拉高直写使能，时钟沿同时写 mstatus、mepc、mcause
io.interrupt_assert := true.B // 【我补全的部分·验收重点】 通知取指下拍改走 handler 地址
io.interrupt_handler_address := io.csr_bundle.mtvec // 【我补全的部分·验收重点】 跳转目标等于有效 mtvec，与硬件中断共用同一处理程序入口，靠 mcause 区分原因
} // 【我补全的部分·验收重点】 ecall/ebreak 分支结束
// 【我补全的部分·验收重点】 情况四：mret（从 trap 返回）。
// 跳回 mepc，MIE 恢复为 MPIE；mepc 和 mcause 原样写回（不改），直写使能仍拉高，
// 因为 mstatus 需要更新。注意本实现 MPIE 位本身保持不变（标准 RISC-V 规定 mret 后
// MPIE 置 1，本实验未做这一步，测试期望 0x1880 变 0x1888 与此一致，验收时如实说明）。
.elsewhen(io.instruction === InstructionsRet.mret) { // 【我补全的部分·验收重点】 当前指令是 mret（0x30200073）时进入；InstructionsRet 是译码文件里的返回指令编码表；mret 也不受 MIE 限制
io.csr_bundle.mstatus_write_data := Cat( // 【我补全的部分·验收重点】 拼恢复后的 mstatus：只改 bit3 即 MIE，令其等于 MPIE（bit7），其余位不变
io.csr_bundle.mstatus(31, 4), // 【我补全的部分·验收重点】 高 28 位原样保留（bit31 到 bit4，含 bit7 的 MPIE 本身，所以 MPIE 不变）
io.csr_bundle.mstatus(7), // 【我补全的部分·验收重点】 这一位落在 bit3 即 MIE：写入 MPIE 的值，恢复进 trap 前的中断开关状态
io.csr_bundle.mstatus(2, 0) // 【我补全的部分·验收重点】 低 3 位原样保留；三段宽度 28 加 1 加 3 等于 32
) // 【我补全的部分·验收重点】 恢复后 mstatus 拼接结束；例：0x1880（MIE 等于 0、MPIE 等于 1）变回 0x1888（MIE 恢复为 1）
io.csr_bundle.mepc_write_data := io.csr_bundle.mepc // 【我补全的部分·验收重点】 mepc 原样写回：返回地址用完不清除，下次 trap 会被新值覆盖
io.csr_bundle.mcause_write_data := io.csr_bundle.mcause // 【我补全的部分·验收重点】 mcause 原样写回：保留最近一次 trap 原因记录
io.csr_bundle.direct_write_enable := true.B // 【我补全的部分·验收重点】 拉高直写使能，主要是为了把恢复后的 mstatus 写回 CSR
io.interrupt_assert := true.B // 【我补全的部分·验收重点】 通知取指下拍改走 handler 地址（这里 handler 地址就是返回地址）
io.interrupt_handler_address := io.csr_bundle.mepc // 【我补全的部分·验收重点】 跳转目标等于有效 mepc，回到被打断程序的下一条指令继续
}.otherwise { // 【我补全的部分·验收重点】 情况五：默认分支——无中断请求（或 MIE 关闭）、当前指令也不是 ecall/ebreak/mret 时，什么都不做；otherwise 兜底保证所有输出在任何输入下都有定义
io.csr_bundle.mstatus_write_data := io.csr_bundle.mstatus // 【我补全的部分·验收重点】 默认把 mstatus 原样送出（直写使能为 0，实际不会写入，只是给输出一个确定值）
io.csr_bundle.mepc_write_data := io.csr_bundle.mepc // 【我补全的部分·验收重点】 默认 mepc 原样送出，不写入
io.csr_bundle.mcause_write_data := io.csr_bundle.mcause // 【我补全的部分·验收重点】 默认 mcause 原样送出，不写入
io.csr_bundle.direct_write_enable := false.B // 【我补全的部分·验收重点】 直写使能拉低：本拍 CSR 不被 CLINT 改动，普通 CSR 写指令可正常提交（false.B 是布尔常量假）
io.interrupt_assert := false.B // 【我补全的部分·验收重点】 不覆盖 PC：取指按普通顺序或普通跳转结果走
io.interrupt_handler_address := 0.U // 【我补全的部分·验收重点】 handler 地址给 0 占位；assert 为 0 时取指不会采用它，给确定值是为满足组合逻辑输出完整驱动

} // 【我补全的部分·验收重点】 when/elsewhen/otherwise 五种情况决策链结束

} // 【我补全的部分·验收重点】 CLINT 模块结束；小结：纯组合决策，优先级硬件中断大于 ecall/ebreak 大于 mret 大于默认
