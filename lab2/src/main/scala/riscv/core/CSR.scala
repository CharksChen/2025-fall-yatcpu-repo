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
[模块角色] CSR 是机器模式（M 模式）控制状态寄存器组，独立于 x0 到 x31 通用寄存器编址。
它保存中断总开关、处理程序入口、返回地址和中断原因，是 CLINT 做中断决策时读写的"状态本"。
[输入（大白话）] 流水线送来：要读哪个 CSR（reg_read_address_id）、本拍有没有 CSR 写指令
（reg_write_enable_id）、写哪个地址（reg_write_address_id）、EX 阶段算出的新值
（reg_write_data_ex）；测试送来 debug 读地址；CLINT 通过 clint_access_bundle 送来
"直写"请求（direct_write_enable 加三个待写数据），一次同时改 mstatus、mepc、mcause。
[输出（大白话）] reg_read_data 是给流水线的 CSR 旧值（组合逻辑，地址到、数据立刻出）；
debug_reg_read_data 是测试专用读口；送给 CLINT 的 mstatus、mtvec、mcause、mepc 是
"本拍将生效的有效状态"（含转发，见下方重点注释）。
[邻居连接] 上游是译码和 EX（CSR 指令的读旧值、算新值）；旁边是 CLINT（读有效状态做
决策、直写回三个寄存器）；下游写回阶段把 reg_read_data 写进通用寄存器 rd。

[验收问题速答]
1. 为什么读是组合逻辑、写要等时钟沿？答：CSR 指令本拍要把旧值写回 rd，读不能等一拍；
写是寄存器状态更新，只能在时钟沿提交，否则同一拍读写同一寄存器会自相矛盾。
2. 为什么要把状态转发给 CLINT？答：本拍 CSR 指令若刚关掉 MIE，CLINT 必须按新状态决策，
否则会按旧 MIE 等于 1 误响应中断；转发让 CLINT 看到下一拍将生效的状态。
3. CLINT 直写和普通 CSR 写同拍撞上谁赢？答：CLINT 赢（when 优先于 elsewhen），
普通写对 mstatus、mepc、mcause 的那一次被丢弃；但 mie、mtvec、mscratch 走独立
when 块，不受直写影响，照常写入。
4. mstatus 的 bit3 和 bit7 是什么？答：bit3 是 MIE 全局中断使能，bit7 是 MPIE，
保存进入 trap 前的 MIE，mret 时用它恢复 MIE。
顺序总线：CSR 读旧值到 EX 算新值到 CLINT 读取本拍有效状态到高优先级直写或普通写入。
*/
package riscv.core // 本文件属于 riscv.core 包，与 CLINT、译码等核心模块同包，可直接互相引用

import chisel3._ // 引入 Chisel 全部基础构件：Module、Bundle、RegInit、Mux、when、UInt、Bool 等
import chisel3.util._ // 引入工具库：本文件用到 MuxLookup（按地址查表输出）
import riscv.Parameters // 引入全局参数：DataWidth 等于 32 位、CSRRegisterAddrWidth 等于 12 位


// CSR 用 12 位地址寻址（RISC-V 规范规定 CSR 地址空间是 12 位），下面是本实验用到的 8 个地址常量。
// 注意：这些是"地址"不是寄存器本身；object 里的 val 是 Scala 编译期常量，生成硬件时就是立即数。
object CSRRegister { // object 是单例对象，这里当作常量表用，不生成硬件电路
// Refer to Spec. Vol.II Page 8-10（地址定义出自 RISC-V 特权架构规范）
val MSTATUS = 0x300.U(Parameters.CSRRegisterAddrWidth) // mstatus 地址 0x300：全局中断使能（bit3=MIE）和陷阱前状态保存（bit7=MPIE）；.U(12.W) 把常量定宽为 12 位无符号数，与地址信号同宽才能用 === 比较
val MIE = 0x304.U(Parameters.CSRRegisterAddrWidth) // mie 地址 0x304：各类机器中断的局部使能位集合（本实验中断决策主要看 mstatus.MIE，这个寄存器只存不用，见下方说明）
val MTVEC = 0x305.U(Parameters.CSRRegisterAddrWidth) // mtvec 地址 0x305：中断/异常处理程序入口地址，trap 时 PC 跳到这里
val MSCRATCH = 0x340.U(Parameters.CSRRegisterAddrWidth) // mscratch 地址 0x340：机器模式临时暂存寄存器，处理程序进门时可用来暂存一个通用寄存器，本实验流程不依赖它
val MEPC = 0x341.U(Parameters.CSRRegisterAddrWidth) // mepc 地址 0x341：保存 trap 处理完后要返回的 PC，mret 时跳回这里
val MCAUSE = 0x342.U(Parameters.CSRRegisterAddrWidth) // mcause 地址 0x342：保存 trap 原因，最高位 1 表示异步中断、0 表示同步异常，低位是原因码
val CycleL = 0xc00.U(Parameters.CSRRegisterAddrWidth) // CycleL 地址 0xc00：64 位周期计数器的低 32 位只读窗口
val CycleH = 0xc80.U(Parameters.CSRRegisterAddrWidth) // CycleH 地址 0xc80：64 位周期计数器的高 32 位只读窗口
} // CSRRegister 常量表结束

// CSR 模块本体：extends Module 表示这是一个硬件模块，自带隐含的 clock 和 reset 信号
class CSR extends Module { // class 定义模块蓝图，实例化时用 Module(new CSR)
val io = IO(new Bundle { // io 是模块对外端口包；IO(...) 把 Bundle 声明为端口；val io 必须是这个名字
val reg_read_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入，12 位：流水线本拍要读的 CSR 地址（后缀 id 表示来自译码阶段的地址信息）
val reg_write_enable_id= Input(Bool()) // 输入，1 位：本拍是否有 CSR 写指令要提交（1 等于要写）；注意它同时被转发逻辑用来判断"本拍是否正在写某寄存器"
val reg_write_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入，12 位：CSR 写指令的目标地址，与 reg_write_enable_id 配套
val reg_write_data_ex= Input(UInt(Parameters.DataWidth)) // 输入，32 位：EX 阶段算出的 CSR 新值（csrrw 直接是源操作数，csrrs/csrrc 是旧值或/与非源操作数的结果，在 Execute 里算好）
val debug_reg_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth)) // 输入，12 位：测试专用读地址，正常运行不接有效信号

val debug_reg_read_data = Output(UInt(Parameters.DataWidth)) // 输出，32 位：测试专用读数据，与 debug 读地址组合对应
val reg_read_data = Output(UInt(Parameters.DataWidth)) // 输出，32 位：给流水线的 CSR 旧值，送 EX 参与运算并最终写回 rd

val clint_access_bundle = Flipped(new CSRDirectAccessBundle) // 与 CLINT 的双向接口包；CSRDirectAccessBundle 按 CLINT 视角定义方向，Flipped 把每个信号方向整体翻转：原 Input 变 Output（CSR 把状态送给 CLINT），原 Output 变 Input（CSR 接收 CLINT 的直写数据和使能）
}) // io 端口包定义结束

// 下面 6 个是真正的硬件寄存器。RegInit(类型, 复位值) 表示带同步复位的寄存器：
// reset 有效时装入复位值 0，平时在时钟上升沿装入:= 右边的值；没有赋值时保持原值。
// mstatus bit3 等于 MIE 全局中断使能，bit7 等于 MPIE 保存进入 trap 前的使能状态。
val mstatus = RegInit(UInt(Parameters.DataWidth), 0.U) // mstatus 寄存器，32 位，复位为 0，即上电默认关中断（MIE 等于 0），程序必须主动置位才响应中断
val mie = RegInit(UInt(Parameters.DataWidth), 0.U) // mie 寄存器，32 位，复位为 0：各类机器中断局部使能；本实验 CLINT 只看 mstatus.MIE，所以它只被读写保存、不参与决策（追问：为什么不用它？答：教学简化，Timer/UART 的使能没有再细分到 mie 的 MTIE/MEIE 位）
val mtvec = RegInit(UInt(Parameters.DataWidth), 0.U) // mtvec 寄存器，32 位，复位为 0：trap 入口地址；程序启动后必须先写它，否则 trap 会跳到地址 0
val mscratch = RegInit(UInt(Parameters.DataWidth), 0.U) // mscratch 寄存器，32 位，复位为 0：处理程序临时暂存用，本实验未用
val mepc = RegInit(UInt(Parameters.DataWidth), 0.U) // mepc 寄存器，32 位，复位为 0：trap 返回地址，由 CLINT 直写或 CSR 指令写
val mcause = RegInit(UInt(Parameters.DataWidth), 0.U) // mcause 寄存器，32 位，复位为 0：trap 原因码，由 CLINT 直写或 CSR 指令写
// cycles 是 64 位递增周期计数器，提供低 32 位与高 32 位两个只读观察窗口（0xc00 读低半、0xc80 读高半）。
val cycles = RegInit(UInt(64.W), 0.U) // cycles 寄存器，64 位（64.W 是位宽字面量），复位为 0；比数据通路宽一倍，所以分两次读
// 查找表把 CSR 地址映射为当前寄存器内容；MuxLookup 实现组合读取（本质是一组多路选择器）。
val regLUT = // regLUT 是 Scala 层面的地址到信号映射表，本身不生成寄存器，只供下面两个 MuxLookup 展开成组合逻辑
IndexedSeq( // IndexedSeq 是 Scala 有序集合，这里装 8 对"地址到寄存器值"的映射
CSRRegister.MSTATUS -> mstatus, // 地址 0x300 映射到 mstatus 当前值；箭头是 Scala 的键值对语法
CSRRegister.MIE -> mie, // 地址 0x304 映射到 mie 当前值
CSRRegister.MTVEC -> mtvec, // 地址 0x305 映射到 mtvec 当前值
CSRRegister.MSCRATCH -> mscratch, // 地址 0x340 映射到 mscratch 当前值
CSRRegister.MEPC -> mepc, // 地址 0x341 映射到 mepc 当前值
CSRRegister.MCAUSE -> mcause, // 地址 0x342 映射到 mcause 当前值
CSRRegister.CycleL -> cycles(31, 0), // 地址 0xc00 映射到 cycles 的低 32 位；cycles(31, 0) 是位切片，取 bit31 到 bit0
CSRRegister.CycleH -> cycles(63, 32), // 地址 0xc80 映射到 cycles 的高 32 位；取 bit63 到 bit32
) // regLUT 映射表结束；注意表里没有的地址读出默认值 0（见下面 MuxLookup 第二个参数）
cycles := cycles + 1.U // 无条件每周期加 1：:= 是 Chisel 硬件赋值，右边是当前值加 1，时钟沿把结果写回 cycles；1.U 是无符号常量 1；它与中断、CSR 指令无关，就是个自由运行计时器（追问：写 0xc00 能改它吗？答：不能，下方写逻辑根本不处理 CycleL/CycleH 地址，只读）

// If the pipeline and the CLINT are going to read and write the CSR at the same time, let the pipeline write first.
// This is implemented in a single cycle by passing reg_write_data_ex to clint and writing the data from the CLINT to the CSR.
// 上面两行英文是骨架原注释，意思是：流水线和 CLINT 同拍都要碰 CSR 时，让流水线先写——
// 实现上是把 reg_write_data_ex 转发给 CLINT 看，同时把 CLINT 算出的直写数据写进 CSR（见下方）。
// 普通读口供 EX 和 WB 获取旧值；独立 debug 口用于测试。两个读口互不干扰，可同拍读不同地址。
io.reg_read_data := MuxLookup(io.reg_read_address_id, 0.U,regLUT) // 组合读：MuxLookup(地址, 默认值, 映射表)，地址命中哪一行就输出哪个寄存器的当前值，没命中输出 0；没有时钟参与，地址一变输出立刻变——这就是 CSR 指令能本拍拿到旧值的原因
io.debug_reg_read_data := MuxLookup(io.debug_reg_read_address, 0.U,regLUT) // 测试读口同理：debug 地址查同一张表输出；注意它读的是寄存器当前值，不含转发，所以测试里检查 mepc/mcause/mstatus 都要等 clock.step 之后再 expect

// 实验留白原题面：CLINT 应看到 CPU 本拍将生效的 CSR 状态。特别是 CSR 指令同拍清除 MIE 时，
// 不能再按旧状态响应中断。注意组合前递与避免反馈环。
// lab2(CLINTCSR) 标记：下面四组转发 Mux 是学生补全部分。
// what data should be passed from csr to clint (Note: what should clint see is the next state of the CPU)
// 上一行英文题面：该把什么数据从 CSR 传给 CLINT（提示：CLINT 应看到 CPU 的下一状态）。

// 【我补全的部分·验收重点】 状态转发（forwarding）：把"本拍将生效的新状态"提前送给 CLINT。
// Forward the next CSR state to CLINT.
// If a CSR instruction writes this register in the current cycle,
// CLINT sees the EX result instead of the old register value.
// 上面三行英文是补全时写的注释：转发下一状态；本拍有 CSR 指令写该寄存器时，CLINT 看 EX 结果而非旧值。
// 为什么必须转发（老师必问）：寄存器写在时钟沿才生效，CLINT 是组合逻辑、本拍就要决策。
// 例：程序本拍执行 csrrc 清掉 mstatus.MIE 关中断，同拍 Timer 中断请求到达。若 CLINT 看旧
// mstatus（MIE 还是 1），会误响应中断，违背程序"从现在起关中断"的意图。转发后 CLINT 看到
// MIE 已清 0，本拍就不响应。反过来本拍刚开中断（置 MIE）也能同拍被看到。
// 为什么不会形成组合反馈环：转发的是 EX 已算好的 reg_write_data_ex，不依赖 CLINT 的输出；
// CLINT 的直写数据只进寄存器（时序元件），不回流到本拍的转发 Mux，所以无环。
// 追问：为什么只转发 4 个？答：CLINT 决策只读 mstatus（看 MIE、算新 mstatus）、mtvec
// （跳转目标）、mepc（mret 跳回目标）、mcause（mret 时原样写回）；mie/mscratch/cycles
// 它不读，无需转发。

io.clint_access_bundle.mstatus := Mux( // 【我补全的部分·验收重点】 给 CLINT 的 mstatus 有效值：Mux(条件, 条件真时的值, 条件假时的值)，纯组合选择
io.reg_write_enable_id && // 【我补全的部分·验收重点】 条件前半：本拍确有 CSR 写指令（&& 是硬件与，两个条件都要成立）；单看地址不够，因为没写指令时地址线可能是任意残留值
(io.reg_write_address_id === CSRRegister.MSTATUS), // 【我补全的部分·验收重点】 条件后半：写的地址正是 mstatus（0x300）；=== 是 Chisel 硬件相等比较，生成比较器电路，不同于 Scala 的 ==
io.reg_write_data_ex, // 【我补全的部分·验收重点】 条件真：CLINT 看 EX 算出的新 mstatus（下一拍将生效的值），例如刚清掉 MIE 的新状态
mstatus // 【我补全的部分·验收重点】 条件假：本拍没人写 mstatus，CLINT 看寄存器当前值
) // 【我补全的部分·验收重点】 mstatus 转发 Mux 结束；输出方向经 Flipped 后是 CSR 向 CLINT 送数

io.clint_access_bundle.mtvec := Mux( // 【我补全的部分·验收重点】 给 CLINT 的 mtvec 有效值，套路与 mstatus 相同
io.reg_write_enable_id && // 【我补全的部分·验收重点】 条件前半：本拍有 CSR 写指令
(io.reg_write_address_id === CSRRegister.MTVEC), // 【我补全的部分·验收重点】 条件后半：写的地址是 mtvec（0x305）；若程序本拍刚改处理程序入口又同拍来中断，应跳新入口而不是旧入口，所以 mtvec 也要转发
io.reg_write_data_ex, // 【我补全的部分·验收重点】 条件真：CLINT 看新 mtvec 作为 trap 跳转目标
mtvec // 【我补全的部分·验收重点】 条件假：CLINT 看 mtvec 寄存器当前值
) // 【我补全的部分·验收重点】 mtvec 转发 Mux 结束

io.clint_access_bundle.mcause := Mux( // 【我补全的部分·验收重点】 给 CLINT 的 mcause 有效值
io.reg_write_enable_id && // 【我补全的部分·验收重点】 条件前半：本拍有 CSR 写指令
(io.reg_write_address_id === CSRRegister.MCAUSE), // 【我补全的部分·验收重点】 条件后半：写的地址是 mcause（0x342）；mret 分支要把 mcause 原样写回，若本拍刚有指令改 mcause，写回的应是新值，故需转发
io.reg_write_data_ex, // 【我补全的部分·验收重点】 条件真：CLINT 看新 mcause
mcause // 【我补全的部分·验收重点】 条件假：CLINT 看 mcause 寄存器当前值
) // 【我补全的部分·验收重点】 mcause 转发 Mux 结束

io.clint_access_bundle.mepc := Mux( // 【我补全的部分·验收重点】 给 CLINT 的 mepc 有效值
io.reg_write_enable_id && // 【我补全的部分·验收重点】 条件前半：本拍有 CSR 写指令
(io.reg_write_address_id === CSRRegister.MEPC), // 【我补全的部分·验收重点】 条件后半：写的地址是 mepc（0x341）；若本拍指令刚改返回地址又同拍执行 mret，应跳新 mepc，故需转发
io.reg_write_data_ex, // 【我补全的部分·验收重点】 条件真：CLINT 看新 mepc，mret 时以此为跳回目标
mepc // 【我补全的部分·验收重点】 条件假：CLINT 看 mepc 寄存器当前值
) // 【我补全的部分·验收重点】 mepc 转发 Mux 结束



// 【我补全的部分·验收重点】 写通路一：CLINT 直写，优先级最高。
// CLINT 直写可在同一周期同时修改 mstatus/mepc/mcause 以完成陷入或返回——普通 CSR 指令
// 一次只能写一个寄存器，trap 时却要同时保存 mepc、写 mcause、改 mstatus，所以需要这条专线。
// when/elsewhen 语义：when 条件成立执行其块，elsewhen 只在前面条件都不成立时才判断，
// 这正是"CLINT 优先于普通写"的硬件实现（生成的是带优先级的选择逻辑）。
when(io.clint_access_bundle.direct_write_enable) { // 【我补全的部分·验收重点】 CLINT 本拍要求直写（trap 或 mret 时为 1）则进入此块；direct_write_enable 经 Flipped 后是 CSR 的输入
mstatus := io.clint_access_bundle.mstatus_write_data // 【我补全的部分·验收重点】 时钟沿把 CLINT 算好的新 mstatus 写入（trap 时 MPIE 保存旧 MIE 且 MIE 清 0；mret 时 MIE 恢复为 MPIE）
mepc := io.clint_access_bundle.mepc_write_data // 【我补全的部分·验收重点】 时钟沿把返回地址写入 mepc（trap 时是下一条 PC，mret 时是原值写回）
mcause := io.clint_access_bundle.mcause_write_data // 【我补全的部分·验收重点】 时钟沿把原因码写入 mcause（mret 时是原值写回）
// 仅在 CLINT 不直写时，普通 CSR 指令才能提交对三个中断状态寄存器的写入。
}.elsewhen(io.reg_write_enable_id) { // 【我补全的部分·验收重点】 CLINT 不直写且本拍有 CSR 写指令时才走普通写；同拍撞车时普通写对这三个寄存器的修改被丢弃——追问：丢弃合理吗？答：trap/mret 是更紧急的控制流事件，且被丢弃的写指令本身要么是 trap 前最后一条、其效果已被转发给 CLINT 决策，要么与 trap 同拍不应再生效
when(io.reg_write_address_id === CSRRegister.MSTATUS) { // 【我补全的部分·验收重点】 普通写地址是 mstatus（0x300）时
mstatus := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把 EX 算出的新值写进 mstatus
}.elsewhen(io.reg_write_address_id === CSRRegister.MEPC) { // 【我补全的部分·验收重点】 否则若地址是 mepc（0x341）；elsewhen 链保证一次只写一个寄存器，因为一条 CSR 指令只有一个目标地址
mepc := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把新值写进 mepc（软件也可手动改返回地址）
}.elsewhen(io.reg_write_address_id === CSRRegister.MCAUSE) { // 【我补全的部分·验收重点】 否则若地址是 mcause（0x342）
mcause := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把新值写进 mcause
} // 【我补全的部分·验收重点】 三个地址的普通写判断结束；地址是其他值时此块什么都不写
} // 【我补全的部分·验收重点】 直写优先、普通写次之的 when/elsewhen 结构结束

// 【我补全的部分·验收重点】 写通路二：mie/mtvec/mscratch 另走普通写入通路，
// 不属于 CLINT 同时直写的三个寄存器，所以用独立的 when 块，与上面直写互不阻塞：
// 即使本拍 CLINT 直写，一条写 mtvec 的 CSR 指令仍能生效（CLINT 直写本来就不改 mtvec）。
// 追问：两个 when 块同拍都给同一寄存器赋值会怎样？答：Chisel 里后写的:= 覆盖先写的；
// 但这里两块管的寄存器集合不重叠（上块管 mstatus/mepc/mcause，下块管 mie/mtvec/mscratch），
// 所以不存在覆盖冲突。
when(io.reg_write_enable_id) { // 【我补全的部分·验收重点】 本拍有 CSR 写指令时判断下面三个地址；注意这里不看 direct_write_enable，这正是它独立于直写的原因
when(io.reg_write_address_id === CSRRegister.MIE) { // 【我补全的部分·验收重点】 写地址是 mie（0x304）时
mie := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把新值写进 mie（只保存，本实验决策不读它）
}.elsewhen(io.reg_write_address_id === CSRRegister.MTVEC){ // 【我补全的部分·验收重点】 否则若写地址是 mtvec（0x305）
mtvec := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把新入口地址写进 mtvec；同拍转发已让 CLINT 提前看到这个新值
}.elsewhen(io.reg_write_address_id === CSRRegister.MSCRATCH) { // 【我补全的部分·验收重点】 否则若写地址是 mscratch（0x340）
mscratch := io.reg_write_data_ex // 【我补全的部分·验收重点】 时钟沿把新值写进 mscratch
} // 【我补全的部分·验收重点】 三个地址判断结束；写 CycleL/CycleH 或未定义地址时无任何寄存器被写，等于写被忽略
} // 【我补全的部分·验收重点】 独立普通写 when 块结束


} // 【我补全的部分·验收重点】 CSR 模块结束；小结：读组合、写时序、转发给 CLINT 看下一状态、直写优先级最高
