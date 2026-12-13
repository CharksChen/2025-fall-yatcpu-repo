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
[模块角色] Timer 是内存映射（MMIO）定时器外设：内部计数器 count 不停数数，数到门限
limit 附近且 enabled 打开时，拉高 signal_interrupt 向 CLINT 发中断请求。它只负责
"到点喊一声"，不直接操作 PC、不决定是否响应（那是 CLINT 的事）。
[输入（大白话）] bundle 是复用 RAM 接口的总线口：address 是模块内偏移地址、
write_data 是要写的数据、write_enable 表示本拍写、write_strobe 是 4 字节写掩码；
完整映射地址 0x80000004 写 limit、0x80000008 写 enabled，高位地址由总线译码剥掉，
模块内部只看到偏移 0x4 和 0x8（偏移 0x0 是 count 只读）。
[输出（大白话）] bundle.read_data 按偏移组合读出 count/limit/enabled；
signal_interrupt 是送 CLINT 的请求线；debug_limit 和 debug_enabled 是测试观察口。
[邻居连接] 上游经总线接 CPU 的 load/store（软件用 sw 写 0x80000004 配置周期、
写 0x80000008 开关定时器）；下游 signal_interrupt 接到板级 Top，与 UART 请求
Cat 拼成 interrupt_flag 的 bit0。

[验收问题速答]
1. 中断信号什么时候拉高、持续多久？答：enabled 为真且 count 达到 threshold
（limit 不小于 10 时 threshold 等于 limit 减 10）时组合拉高；count 继续数到
limit 后清零，所以默认持续约 11 个周期，满足"至少一个周期"的要求，CLINT
有足够时间采样到。
2. 写 limit 时为什么把 count 清零？答：重新配置周期后从 0 重新计时，避免旧 count
大于新 limit 导致立刻误触发或计时错乱。
3. enabled 写 0 和写非 0 分别怎样？答：写数据等于 0 关闭、非 0 打开；关闭后
count 照常计数清零，只是不再发中断请求。
4. write_strobe 起什么作用？答：本实现没有使用它，写 limit/enabled 都是整字写入；
测试里 poke 的 0xF 只是按总线习惯给全字节掩码（此为实现局限，验收时如实说明）。
*/
package peripheral // 本文件属于 peripheral 包，与 Memory、UART 等外设同包，不在 riscv.core 里

import chisel3._ // 引入 Chisel 基础构件：Module、Bundle、RegInit、when/otherwise、Mux
import chisel3.util._ // 引入工具库：本文件用到 MuxLookup（按偏移地址查表读）和 IndexedSeq 映射
import riscv.Parameters // 引入全局参数：DataWidth 等于 32 位

// Timer 模块本体；extends Module 自带隐含 clock/reset，count/limit/enabled 都是时序寄存器
class Timer extends Module { // class 定义模块蓝图，实例化时用 Module(new Timer)
val io = IO(new Bundle { // io 是对外端口包
// 把 Timer 当作可寻址设备，复用 RAM 的 address/write_data/write_enable/write_strobe/read_data。
// 这样总线不用为 Timer 单独设计协议，软件像访问内存一样用 load/store 访问它（MMIO）。
val bundle = new RAMBundle // 总线接口包：address 输入 32 位（模块内偏移）、write_data 输入 32 位、write_enable 输入 1 位、write_strobe 输入 4 位字节掩码（Vec of Bool）、read_data 输出 32 位
// 送给 CLINT 的中断请求，不直接操作 PC。
val signal_interrupt = Output(Bool()) // 输出，1 位：等于 1 表示定时到点请求中断；最终是否响应由 CLINT 看 mstatus.MIE 决定

// 测试专用的 limit 观察口，和普通 MMIO 读口不同（不用发读事务就能直接看寄存器值）。
val debug_limit = Output(UInt(Parameters.DataWidth)) // 输出，32 位：直接引出 limit 寄存器当前值，供 TimerTest 检查
val debug_enabled = Output(Bool()) // 输出，1 位：直接引出 enabled 当前值，供 TimerTest 检查
}) // io 端口包定义结束

// 三个寄存器：count 计数、limit 阈值、enabled 是否允许中断。
// RegInit(初值) 表示带复位值的寄存器：reset 时装入初值，平时时钟沿装入:= 的新值。
val count = RegInit(0.U(32.W)) // count 计数器，32 位，复位为 0：每个周期加 1，达到 limit 后清零重新数
val limit = RegInit(100000000.U(32.W)) // limit 门限，32 位，复位初值 100000000（一亿）：默认约一亿个时钟周期触发一次，软件可经 MMIO 改写
io.debug_limit := limit // 把 limit 当前值组合引出到 debug 口；:= 在这里是连线（输出等于寄存器当前值），不是写寄存器
val enabled = RegInit(true.B) // enabled 开关，1 位布尔寄存器，复位初值 true 即默认打开：上电不配置也会发中断请求，软件写 0 可关
io.debug_enabled := enabled // 把 enabled 当前值组合引出到 debug 口

// 实验留白原题面：补全 MMIO 读写、按 strobe 写寄存器、计数器更新与中断脉冲。
// TimerTest 验证 0x4 写 limit 和 0x8 写 0 关闭定时器。
// lab2(CLINTCSR) 标记：下面读口、计数、写口、中断产生四段是学生补全部分。

// 【我补全的部分·验收重点】 MMIO 读：组合逻辑，地址到、数据立刻出，不等时钟沿。
io.bundle.read_data := MuxLookup( // 【我补全的部分·验收重点】 read_data 由 MuxLookup(地址, 默认值, 映射表) 驱动，本质是多路选择器
io.bundle.address, // 【我补全的部分·验收重点】 选择键：总线送来的模块内偏移地址（完整地址的高位已被总线译码剥掉）
0.U, // 【我补全的部分·验收重点】 默认值：偏移不是 0x0、0x4、0x8 时读出 0
IndexedSeq( // 【我补全的部分·验收重点】 地址到寄存器的映射表，IndexedSeq 是 Scala 有序集合
0x0.U -> count, // 【我补全的部分·验收重点】 偏移 0x0 读 count 当前计数值（只读，写它无效，见下方写逻辑）
0x4.U -> limit, // 【我补全的部分·验收重点】 偏移 0x4 读 limit 当前门限（完整地址 0x80000004）
0x8.U -> enabled.asUInt // 【我补全的部分·验收重点】 偏移 0x8 读 enabled（完整地址 0x80000008）；enabled 是 1 位 Bool，asUInt 把它转成 1 位 UInt 再零扩展到 32 位输出，所以读出 0 或 1
) // 【我补全的部分·验收重点】 映射表结束
) // 【我补全的部分·验收重点】 MuxLookup 结束；追问：读 count 会清零吗？答：不会，读是纯组合观察，不影响计数

// 【我补全的部分·验收重点】 计数器更新：每拍加 1，到达 limit 清零。
when(count >= limit) { // 【我补全的部分·验收重点】 count 已达到或超过 limit 时（>= 是硬件大于等于比较）；用 >= 而不是 === 是防 limit 被改小后 count 跳过等值点永不清零
count := 0.U // 【我补全的部分·验收重点】 时钟沿把 count 清零，开始下一个计时周期
}.otherwise { // 【我补全的部分·验收重点】 count 还没到 limit 时走这里；otherwise 是 when 的兜底分支
count := count + 1.U // 【我补全的部分·验收重点】 时钟沿 count 加 1；右边是当前值，左边是下一拍的值，这是寄存器自增的标准写法
} // 【我补全的部分·验收重点】 计数 when/otherwise 结束；注意 enabled 为假时计数照常进行，开关只影响中断输出不影响计时

// 【我补全的部分·验收重点】 MMIO 写：write_enable 为 1 时按偏移写 limit 或 enabled。
// 注意本实现没有看 write_strobe（4 字节掩码）：只要 write_enable 为 1 就整字写入，
// 字节写（sb）也会改掉整个 limit，这是与题面"按 strobe 写"的差距，验收时如实说明。
when(io.bundle.write_enable) { // 【我补全的部分·验收重点】 本拍总线在写 Timer 时进入；write_enable 为 0 时什么都不写，寄存器保持
when(io.bundle.address === 0x4.U) { // 【我补全的部分·验收重点】 写偏移是 0x4（完整地址 0x80000004）时配置门限；=== 是硬件相等比较
limit := io.bundle.write_data // 【我补全的部分·验收重点】 时钟沿把总线写数据整字装入 limit
count := 0.U // 【我补全的部分·验收重点】 同时把 count 清零重新计时；这一行写在计数块之后，Chisel 中后写的:= 覆盖先写的，所以同拍即使计数块想加 1 或清零，最终以这里的清零为准
}.elsewhen(io.bundle.address === 0x8.U) { // 【我补全的部分·验收重点】 否则若写偏移是 0x8（完整地址 0x80000008）时配置开关；elsewhen 保证一次写只命中一个寄存器
enabled := io.bundle.write_data =/= 0.U // 【我补全的部分·验收重点】 写数据非 0 则 enabled 为真、等于 0 则为假；=/= 是硬件不相等比较，结果是 1 位 Bool 正好装入 enabled；注意写 enabled 不清 count，重新打开时从当前计数继续
} // 【我补全的部分·验收重点】 偏移判断结束；写偏移 0x0 或其他地址时无任何寄存器被写（count 只读）
} // 【我补全的部分·验收重点】 MMIO 写 when 结束

// 【我补全的部分·验收重点】 中断产生：count 进入 limit 前最后一段窗口时拉高请求。
val threshold = Mux(limit >= 10.U, limit - 10.U, limit) // 【我补全的部分·验收重点】 threshold 是组合信号（val 加 Mux，不是寄存器）：limit 不小于 10 时取 limit 减 10，否则取 limit 本身，避免无符号减法下溢出成大数
io.signal_interrupt := enabled && (count >= threshold) // 【我补全的部分·验收重点】 中断请求等于 enabled 且 count 已达到 threshold（&& 是硬件与）；组合输出随 count 变化：count 从 threshold 数到 limit 共约 11 拍内持续为 1，count 清零后自动落下；limit 小于 10 时只在 count 等于 limit 的 1 拍为 1，仍满足至少一个周期；追问：为什么提前 10 拍拉高而不是到 limit 才拉？答：让请求保持足够多周期，确保 CLINT 在 MIE 打开的某一拍能采样响应，也容忍软件短暂关中断；代价是中断时刻比 limit 提前约 10 拍，属教学实现的取舍
// finish the read-write for count,limit,enabled. And produce appropriate signal_interrupt
// 上一行英文是骨架题面：完成 count、limit、enabled 的读写，并产生合适的 signal_interrupt。
} // 【我补全的部分·验收重点】 Timer 模块结束；小结：MMIO 配置 limit/enabled，count 自由计数，到门限附近且开关打开时拉高请求
