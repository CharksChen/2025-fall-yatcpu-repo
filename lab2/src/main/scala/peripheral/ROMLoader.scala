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
ROMLoader：上电加载器。把 InstructionROM 里的程序逐字搬进 RAM：
第 k 个字从 ROM 索引 k 读出，写到 RAM 字节地址 load_address + 4k
（load_address 由外部给 Parameters.EntryAddress=0x1000）。搬完拉高 load_finished，
外部据此把 RAM 总线从加载器切换给 CPU、并把 instruction_valid 给 CPU 让它开始取指。
时序：一拍搬一个字。address 寄存器从 0 数到 capacity-1，期间 write_enable=1；
写最后一个字的那拍同时把 valid 置 1，下一拍 load_finished=1 且停止写。
ROM 是异步读（Mem），所以 rom_address 给出当拍 rom_data 就是对应指令字，
同一拍就能把写信号送给 RAM、时钟边沿写入，不需要等待读延迟。
连接关系：rom_address → InstructionROM.address；rom_data ← InstructionROM.data；
bundle（Flipped，主设备视角）接 Memory.bundle（加载期间独占，之后让给 CPU）；
load_address ← 常量 0x1000；load_finished → CPU.instruction_valid 和总线切换条件。
可能的验收问题：
Q1：为什么写地址要左移 2？ A：address 是字索引，RAM 要字节地址，
左移 2 等于乘 4，再加基址 0x1000，得到第 k 个字的存放位置。
Q2：load_finished 什么时候变 1？ A：写最后一个字（address=capacity-1）的时钟边沿
valid 被置 1，之后 load_finished 恒为 1，加载器永久停工（复位后才重来）。
Q3：为什么先给默认值再在 when 里覆盖？ A：Chisel 同一信号后赋值覆盖先赋值；
先给安全默认（不写），条件成立时再改成真写信号，保证任何情况下输出都有定义。
Q4：write_strobe 为什么四位全 1？ A：搬运的是完整 32 位指令字，四个字节都要写。
*/
package peripheral // 包名：外设包

import chisel3._ // Chisel 本体：Module/RegInit/when/VecInit 等
import riscv.Parameters // 全局参数：AddrWidth=32.W、InstructionWidth=32.W、WordSize=4

class ROMLoader(capacity: Int) extends Module { // 加载器模块；capacity=要搬运的字数（来自 InstructionROM.capacity，elaboration 期整数）
val io = IO(new Bundle { // 端口定义
val bundle = Flipped(new RAMBundle) // 访存总线（主设备视角，方向翻转）：加载期间接 Memory，把指令字写进 RAM

val rom_address = Output(UInt(Parameters.AddrWidth)) // 输出：给 InstructionROM 的字索引地址，32 位（从 0 递增）
val rom_data = Input(UInt(Parameters.InstructionWidth)) // 输入：ROM 在该索引处读出的 32 位指令字（异步读，当拍有效）

val load_address = Input(UInt(Parameters.AddrWidth)) // 输入：程序在 RAM 中的起始字节地址，外部接常量 EntryAddress=0x1000
val load_finished = Output(Bool()) // 输出：加载完成标志，1 位；变 1 后外部切换总线并放行 CPU 取指
}) // IO 定义结束

val address = RegInit(0.U(32.W)) // 字索引计数寄存器，32 位，RegInit 复位值为 0；每搬一个字加 1
val valid = RegInit(false.B) // 完成标志寄存器，复位为 false；置 true 后不再清零（直到复位）

io.bundle.write_strobe:= VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 默认值：字节掩码全 0（不写任何字节）；下面 when 里会覆盖
io.bundle.address:= 0.U // 默认值：写地址 0 占位
io.bundle.write_data:= 0.U // 默认值：写数据 0 占位
io.bundle.write_enable:= false.B // 默认值：写使能 0——加载结束后靠这一行保证不再误写 RAM
when(address <= (capacity - 1).U) { // when 是硬件条件：还没搬完（索引不超过最后一个字 capacity-1）时执行搬运；<= 是无符号比较
io.bundle.write_enable:= true.B // 覆盖默认：本拍要写 RAM（后赋值覆盖先赋值，Chisel 的优先级规则）
io.bundle.write_data:= io.rom_data // 覆盖默认：写数据 = ROM 当前索引读出的指令字
io.bundle.address:= (address << 2.U).asUInt + io.load_address // ★覆盖默认：RAM 字节地址 = 字索引左移 2（乘 4）+ 基址 0x1000；asUInt 把移位结果转回无符号
io.bundle.write_strobe:= VecInit(Seq.fill(Parameters.WordSize)(true.B)) // 覆盖默认：4 个字节掩码全 1，整字写入
address:= address + 1.U // 寄存器下一值：索引加 1，下一拍搬下一个字（时钟边沿才真正更新）
when(address === (capacity - 1).U) { // 嵌套 when：正在写最后一个字时（=== 硬件相等比较）
valid:= true.B // 把完成标志的下一值置 true：本拍写完最后一个字，下一拍 load_finished 就变 1
} // 内层 when 结束：不是最后一个字时 valid 保持原值（寄存器无赋值即保持）
} // 外层 when 结束：address 超过 capacity-1 后不再进入，输出回到上面的安全默认值，永久停工
io.load_finished:= valid // 完成标志直通输出：valid 寄存器为 1 时恒输出 1
io.rom_address:= address // 当前字索引直通给 ROM：ROM 异步读出该字，下一拍索引加 1 后读下一个；搬完后停在 capacity（越界读一个字，无人使用）
} // ROMLoader 结束
