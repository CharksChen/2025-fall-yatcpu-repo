// Copyright 2022 Howard Lau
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

/*
文件头说明（lab2 版，与 lab1 的区别在下面标出）
角色：CPU 对外的“接口清单”，只定义端口不含逻辑；CPU.scala 用 IO(new CPUBundle)
  把它变成 CPU 引脚，顶层 Top 再接到内存、Timer、UART 等外设。
输入输出（站在 CPU 视角）：
  输出 instruction_address（32 位）：当前 PC，即要取的指令地址；
  输入 instruction（32 位）：外界读回的指令机器码；
  输入 instruction_valid（1 位）：指令是否有效，无效时 PC 保持不动；
  输入 interrupt_flag（32 位，lab2 新增）：外设的中断请求向量，bit0=Timer、bit1=UART；
  memory_bundle：访存信号组，方向经 Flipped 翻转（见下）；
  输出 deviceSelect（3 位）：访存地址最高 3 位选中的外设编号；
  调试口两组（lab2 改名并新增一组）：regs_debug_* 看通用寄存器（5 位地址），
      csr_regs_debug_* 看 CSR 寄存器（12 位地址）。
与邻居的连接：interrupt_flag 在 CPU 内部直达 CLINT，由 CLINT 结合 mstatus 的
  MIE 位（bit3）决定是否真的陷入；注意它只是“请求”，不是“命令 CPU 跳转”的信号，
  真正命令取指模块跳到中断处理程序的是 CLINT 产生的 interrupt_assert（CPU 内部信号，
  不出现在这个对外接口里）。
验收可能问：
  问：interrupt_flag 和 interrupt_assert 有什么区别？答：前者是外设提出的请求
      （对外接口，32 位向量），后者是 CLINT 审查后（看 MIE 是否开）发给取指模块的
      陷入命令（CPU 内部 1 位信号）；请求了不等于一定被接纳。
  问：为什么通用寄存器调试地址 5 位、CSR 调试地址 12 位？答：通用寄存器 32 个
      需 5 位，CSR 地址空间 4096 个需 12 位，与指令里 rs1/rd 字段 5 位、CSR 地址
      字段 [31:20] 共 12 位对应。
  问：memory_bundle 为什么 Flipped？答：RAMBundle 按内存视角定义方向，CPU 视角
      正好相反，Flipped 整体翻转每个成员方向。
  问：lab2 比 lab1 的接口多了什么？答：多了 interrupt_flag 输入和 CSR 调试口，
      通用寄存器调试口改名为 regs_debug_* 以便和 CSR 调试口区分。
*/

/*
CPU外部接口。区分interrupt_flag（外设提出的请求）和CLINT内部interrupt_assert（CPU决定跳转）。
*/
// 包声明：本文件属于 riscv 包，与 Parameters 同包，可直接引用 Parameters。
package riscv

// 导入 Chisel 核心库：Bundle、Input、Output、Flipped、UInt、Bool 来自这里。
import chisel3._
// 导入外设包的 RAMBundle：访存信号集合定义在 peripheral/Memory.scala，这里复用。
import peripheral.RAMBundle

// 定义类 CPUBundle 继承 Bundle：只描述接口形状（信号名、方向、位宽），不含逻辑；
// CPU.scala 里 IO(new CPUBundle) 才生成 CPU 的实际引脚。方向相对 CPU 而言。
class CPUBundle extends Bundle {
  // 输出 instruction_address，32 位：CPU 当前 PC，告诉外界要取哪条指令。
  val instruction_address = Output(UInt(Parameters.AddrWidth))
  // 输入 instruction，32 位：外界内存按 PC 读回的指令机器码，送入取指模块。
  // 位宽写 DataWidth 而非 InstructionWidth，两者同为 32，效果相同。
  val instruction = Input(UInt(Parameters.DataWidth))
  // 输入 instruction_valid，1 位：读回指令是否有效；为 0 时取指模块保持 PC、输出 NOP。
  val instruction_valid = Input(Bool())
  // （原有注释，扩写）下面是 lab2 新增的中断请求输入。
  // 来自Timer/外部设备的中断请求位向量。
  // 输入 interrupt_flag，32 位（InterruptFlagWidth）：外设中断请求向量。实际只用低两位：
  // bit0 是 Timer（定时器到时置 1），bit1 是 UART；顶层用 Cat(uart 信号, timer 信号)
  // 拼成 2 位再零扩展到 32 位送进来。它在 CPU 内部直达 CLINT；CLINT 还要看 mstatus
  // 的 MIE 位（bit3）是否打开，才决定是否陷入——所以这是“请求”不是“命令”。
  val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))
  // （原有注释，扩写）下面是访存接口，方向相对外设翻转。
  // CPU面向外部存储器和MMIO设备的访存接口，方向相对外设翻转。
  // 访存接口 memory_bundle：RAMBundle 按内存视角定义（address/write_data/write_enable/
  // write_strobe 是内存输入，read_data 是内存输出），CPU 视角方向全反，Flipped 整体翻转。
  // CPU 内部接 MemoryAccess，外部接内存与 MMIO 外设（如 Timer 在 0x80000004 起）。
  val memory_bundle = Flipped(new RAMBundle)
  // 输出 deviceSelect，3 位（log2Up(8)=3）：访存地址最高 3 位选中的从设备编号，
  // 顶层据此路由访存请求。SlaveDeviceCountBits 是整数 3，要加 .W 转成位宽。
  val deviceSelect = Output(UInt(Parameters.SlaveDeviceCountBits.W))
  // 输入 regs_debug_read_address，5 位：调试时指定看哪个通用寄存器（x0 到 x31）。
  // lab1 里叫 debug_read_address，lab2 改名加 regs_ 前缀，与下面的 CSR 调试口区分。
  val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
  // 输出 regs_debug_read_data，32 位：被看的通用寄存器的值，来自 RegisterFile 调试读口。
  val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
  // 输入 csr_regs_debug_read_address，12 位（CSRRegisterAddrWidth，lab2 新增）：调试时
  // 指定看哪个 CSR。12 位对应 CSR 地址空间 4096 个，如 mstatus=0x300、mtvec=0x305、
  // mepc=0x341、mcause=0x342。注意别和通用寄存器的 5 位地址混淆。
  val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
  // 输出 csr_regs_debug_read_data，32 位：被看的 CSR 的值，来自 CSR 寄存器组调试读口。
  val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
// CPUBundle 类定义结束，文件结束。
}
