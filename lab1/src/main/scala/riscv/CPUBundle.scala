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
文件头说明（lab1 版）
角色：CPU 对外的“接口清单”。它只定义端口（名字、方向、位宽），不含任何逻辑；
  CPU.scala 用 val io = IO(new CPUBundle) 把它变成 CPU 的引脚，顶层 Top 再把这些
  引脚接到内存和外设上。类比：这是 CPU 芯片的引脚定义图。
输入输出（站在 CPU 视角，Input 是外界给 CPU，Output 是 CPU 给外界）：
  输出 instruction_address（32 位）：CPU 当前想取的指令地址，即 PC；
  输入 instruction（32 位）：外界内存按上一个地址读回的指令机器码；
  输入 instruction_valid（1 位）：读回的指令是否有效，无效时 PC 保持不动；
  memory_bundle：一组访存信号（地址/写数据/写使能/字节掩码/读数据），方向经 Flipped 翻转；
  输出 deviceSelect（3 位）：访存地址最高 3 位选中的外设编号；
  输入 debug_read_address（5 位）、输出 debug_read_data（32 位）：调试口，
      外界给寄存器编号、CPU 回该寄存器的值，仿真和上板看寄存器用。
与邻居的连接：CPU.scala 内部把 instruction_address 接到 InstructionFetch 的 PC 输出，
  instruction 接到取指模块的 instruction_read_data，memory_bundle 接到 MemoryAccess，
  debug 口接到 RegisterFile 的调试读口；外部由 Top 接内存与外设。
验收可能问：
  问：Bundle 和 Module 有什么区别？答：Bundle 只是信号的集合（接口定义），
      Module 是带逻辑的硬件块；CPUBundle 本身不产生电路逻辑。
  问：memory_bundle 为什么要 Flipped？答：RAMBundle 是站在内存/外设视角定义的
      （地址是它的输入、读数据是它的输出），CPU 视角方向正好相反，Flipped 把
      每个成员的方向整体翻转，省得重写一份镜像定义。
  问：取指和访存为什么是两组分开的接口？答：单周期 CPU 同一拍既要取指令又可能
      访存（lw/sw），两条通路并行，所以指令通路和数据通路各有一组端口。
  问：deviceSelect 几位、怎么来的？答：3 位，来自访存地址最高 3 位，8 个从设备
      需要 log2Up(8)=3 位编号。
*/

// 包声明：本文件属于 riscv 包，与 Parameters 同包，所以下面直接写 Parameters 即可。
package riscv

// 导入 Chisel 核心库：Bundle、Input、Output、Flipped、UInt、Bool 都来自这里。
import chisel3._
// 导入外设包里的 RAMBundle：访存接口的信号集合定义在 peripheral/Memory.scala，
// 这里复用它，避免 CPU 和内存两边各写一份、写不一致。
import peripheral.RAMBundle

// 定义类 CPUBundle，继承 Chisel 的 Bundle：Bundle 就是把若干信号打包成一个接口类型。
// 它只是“接口形状”，本身不是模块；CPU.scala 里 IO(new CPUBundle) 才生成真正的引脚。
// 注意：Bundle 里每个 val 必须带方向（Input/Output/Flipped），方向是相对 CPU 而言的。
class CPUBundle extends Bundle {
  // 输出端口 instruction_address，32 位（AddrWidth）：CPU 告诉外界“我要取这个地址的指令”，
  // 值就是当前 PC。外界内存据此读出指令，从下面的 instruction 口送回。
  val instruction_address = Output(UInt(Parameters.AddrWidth))
  // 输入端口 instruction，32 位：外界内存读回的指令机器码，送进取指模块再到译码/执行。
  // 位宽写的是 DataWidth 而不是 InstructionWidth，两者都是 32、数值相同，只是命名上
  // 借用了数据位宽；被问到就如实说“都是 32 位，效果一样”。
  val instruction = Input(UInt(Parameters.DataWidth))
  // 访存接口 memory_bundle，类型是翻转方向后的 RAMBundle。RAMBundle 站在内存视角定义：
  // address、write_data、write_enable、write_strobe（4 位字节写掩码）是内存的输入，
  // read_data 是内存的输出。站在 CPU 视角方向全反：地址等是 CPU 的输出、读数据是 CPU 的输入。
  // Flipped(...) 把 Bundle 内每个成员方向整体翻转，一行搞定，不必重抄一份镜像接口。
  // 这组信号在 CPU 内部接到 MemoryAccess 模块，外部接到内存和各 MMIO 外设。
  val memory_bundle = Flipped(new RAMBundle)
  // 输入端口 instruction_valid，1 位 Bool：外界告诉 CPU“这次读回的指令有效”。
  // 为 0 时取指模块保持 PC 不动、输出 NOP 指令，等内存准备好；为 1 时才正常推进 PC。
  // 它相当于取指通路的握手/就绪信号。
  val instruction_valid = Input(Bool())
  // 输出端口 deviceSelect，3 位（SlaveDeviceCountBits=log2Up(8)=3）：当前访存地址
  // 最高 3 位选中的从设备编号，顶层据此把访存请求路由到内存或某个外设。
  // 注意写法：Parameters.SlaveDeviceCountBits 是整数 3，后面再加 .W 转成位宽；
  // 而 AddrWidth 本身已是位宽，所以不用再加 .W。
  val deviceSelect = Output(UInt(Parameters.SlaveDeviceCountBits.W))
  // 输入端口 debug_read_address，5 位（PhysicalRegisterAddrWidth）：调试时外界指定
  // 想看哪个通用寄存器（0 到 31）。它独立于正常执行通路，不影响程序运行。
  val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
  // 输出端口 debug_read_data，32 位：被调试寄存器的当前值，来自 RegisterFile 的调试读口。
  // 读 x0 时返回 0（寄存器堆内部做了处理）。
  val debug_read_data = Output(UInt(Parameters.DataWidth))
// CPUBundle 类定义结束，文件结束。
}
