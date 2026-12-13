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

/*
文件头说明（lab1 版）
角色：通用寄存器堆，CPU 的“草稿纸”：保存 x0 到 x31 共 32 个 32 位寄存器。
  两个组合读口（rs1、rs2 同拍各读一个）、一个同步写口（时钟沿写入）、
  外加一个调试读口。x0 恒为 0：写它被丢弃、读它永远得 0。
输入输出：输入 write_enable（1 位，写使能）、write_address（5 位，写哪个寄存器即 rd）、
  write_data（32 位，写什么）、read_address1/2（各 5 位，读 rs1/rs2 的编号）、
  debug_read_address（5 位，调试看哪个）；输出 read_data1/2、debug_read_data（各 32 位）。
与邻居的连接：读地址来自 InstructionDecode 切出的 rs1/rs2 字段，读出的数据送 Execute；
  写使能和写地址来自译码（rd 字段），写数据来自 WriteBack 选好的结果；
  调试口经 CPUBundle 通到外界。单周期 CPU 一拍一条指令，本拍写、下一拍读，
  所以不需要“写后立刻读”的旁路转发（lab2 文件末尾注释掉的代码就是那种旁路写法）。
验收可能问：
  问：x0 为什么恒为 0、怎么保证？答：RISC-V 规定 x0 硬连线为 0；这里双重保证：
      写地址为 0 时不写，读地址为 0 时用 Mux 直接返回 0。
  问：读和写时序有什么不同？答：读是组合的，地址一给数据立刻出；写是同步的，
      数据在时钟沿才存进寄存器。所以同拍读刚写的位置读到的是旧值，单周期下无碍。
  问：为什么需要两个读口？答：R 型指令同拍要读 rs1 和 rs2 两个源操作数。
  问：32 个寄存器为什么地址 5 位？答：2 的 5 次方等于 32，5 位正好编码 x0 到 x31，
      与指令里 rs1/rs2/rd 字段各 5 位对应。
*/

// 包声明：riscv.core 包。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、Input、Output、UInt、Bool、RegInit、VecInit、
// Mux、when 都来自这里。
import chisel3._
// 导入 riscv 包的 Parameters：寄存器个数、地址位宽、数据位宽要用它。
import riscv.Parameters

// 定义对象 Registers，继承 Scala 的 Enumeration（普通枚举，不是 ChiselEnum）：
// 给 32 个寄存器起 ABI 名字（zero、ra、sp 等），纯粹是给人看的编号对照表，
// 不生成硬件；本工程其它文件实际也没引用它。注意与 ALUFunctions 的 ChiselEnum 区别：
// 那个要变成硬件信号，这个只是 Scala 层面的名字清单。
object Registers extends Enumeration {
  // 声明枚举值类型别名 Register：Scala Enumeration 的固定写法，表示每个枚举值的类型。
  type Register = Value
  // 枚举值从 zero 开始：声明顺序决定编号，zero 是第 0 个，即 x0，恒为 0。
  val zero,
  // ra 是 x1（返回地址，jal/jalr 把 PC 加 4 存这里）、sp 是 x2（栈指针）、
  // gp 是 x3（全局指针）、tp 是 x4（线程指针）。
  ra, sp, gp, tp,
  // t0、t1、t2 是 x5、x6、x7（临时寄存器）；fp 是 x8（帧指针，也叫 s0，保存寄存器）。
  t0, t1, t2, fp,
  // s1 是 x9（保存寄存器）。
  s1,
  // a0 到 a7 是 x10 到 x17（函数参数和返回值寄存器，a0、a1 也作返回值）。
  a0, a1, a2, a3, a4, a5, a6, a7,
  // s2 到 s11 是 x18 到 x27（保存寄存器，函数调用前后要保持不变）。
  s2, s3, s4, s5, s6, s7, s8, s9, s10, s11,
  // t3 到 t6 是 x28 到 x31（临时寄存器）。等号右边的 Value 是 Enumeration 的固定写法，
  // 表示前面列的每个名字都是一个枚举值，按顺序编号 0 到 31，正好对应 x0 到 x31。
  t3, t4, t5, t6 = Value
// Registers 枚举定义结束。
}

// 定义类 RegisterFile 继承 Module：寄存器堆硬件模块，含 32 个寄存器的状态。
class RegisterFile extends Module {
  // 声明接口 io：IO 把匿名 Bundle 变成模块端口。
  val io = IO(new Bundle {
    // 输入 write_enable，1 位：写使能，译码模块产生。只有需要写 rd 的指令（R/I/L 型、
    // lui、auipc、jal、jalr 等）才为 1；store、分支等不写寄存器的指令为 0。
    val write_enable = Input(Bool())
    // 输入 write_address，5 位：写哪个寄存器，即指令的 rd 字段 [11:7]，译码模块送来。
    val write_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输入 write_data，32 位：写什么数据，WriteBack 模块选好的结果（ALU 结果、内存数据或 PC 加 4）。
    val write_data = Input(UInt(Parameters.DataWidth))

    // 输入 read_address1，5 位：第一个源寄存器编号 rs1（指令 [19:15]），译码模块送来。
    // 特殊情况：lui 指令译码会把它强制成 0，借 x0 的 0 算 0 加立即数。
    val read_address1 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输入 read_address2，5 位：第二个源寄存器编号 rs2（指令 [24:20]）。
    // 只有 R 型、S 型、B 型真正用 rs2，其余指令读出的值不用也无妨。
    val read_address2 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输出 read_data1，32 位：rs1 寄存器的当前值，组合读出，送 Execute 作操作数 1 候选。
    val read_data1 = Output(UInt(Parameters.DataWidth))
    // 输出 read_data2，32 位：rs2 寄存器的当前值，组合读出，送 Execute 作操作数 2 候选，
    // 也送 MemoryAccess 作 store 要存的数据。
    val read_data2 = Output(UInt(Parameters.DataWidth))

    // 输入 debug_read_address，5 位：调试口地址，外界指定看哪个寄存器，不影响正常执行。
    val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输出 debug_read_data，32 位：调试口读出的数据，经 CPUBundle 送到外界观察。
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  // 接口定义结束。
  })
  // 定义寄存器堆本体：一行说清四件事。RegInit(...) 创建带复位值的寄存器组，复位时全为 0；
  // VecInit(...) 把一串初值做成向量；Seq.fill(32)(0.U(32 位)) 生成 32 个 32 位的 0；
  // 个数取 Parameters.PhysicalRegisters 等于 32。所以 registers 是 32 个 32 位寄存器组成的向量，
  // 用 registers(编号) 读写某一个。它们是状态单元，写入在时钟沿生效、读出是组合的。
  // 复位全 0 只是本实现的方便（RISC-V 只规定 x0 为 0，其余复位值未规定），程序不应依赖。
  val registers = RegInit(VecInit(Seq.fill(Parameters.PhysicalRegisters)(0.U(Parameters.DataWidth))))

  // when(!reset.asBool)：不在复位状态时才允许写。reset 是 Module 自带的隐含复位端口，
  // asBool 把它转成 Bool 参与逻辑运算；感叹号取反。复位期间禁止写，避免复位时被乱写；
  // 其实 RegInit 复位值已保证全 0，这层判断是双保险。
  when(!reset.asBool) {
    // 内层 when：写使能为 1 且写地址不是 0 时才真正写。双与号是逻辑与。
    // 不等号写法是等号加斜杠加等号（Chisel 里不能用普通不等号，因为那是 Scala 对象比较）。
    // 写地址为 0 时整行不执行，写 x0 被丢弃——这是 x0 恒 0 的第一重保证。
    when(io.write_enable && io.write_address =/= 0.U) {
      // 把 write_data 存入编号为 write_address 的寄存器：向量动态下标写，硬件上是译码器
      // 选中 32 个寄存器中的一个、在时钟沿把数据存进去，其余寄存器保持不变。
      // 注意生效时刻：本拍给出地址和数据，时钟沿后新值才可见，下一条指令才能读到。
      registers(io.write_address) := io.write_data
    // 内层 when 结束。
    }
  // 外层 when 结束。写口逻辑到此为止：复位中不写、使能为 0 不写、写 x0 不写。
  }

  // 读口 1 的输出赋值：用 Mux 三目选择。Mux(条件, 真值, 假值) 是二选一多路选择器，
  // 纯组合逻辑，地址一变输出立刻变。
  io.read_data1 := Mux(
    // Mux 条件：读地址 1 是否等于 0。三个等号是 Chisel 的硬件相等比较，生成比较器电路；
    // 注意与 Scala 的双等号区分——双等号在编译期比较对象，不生成硬件。
    io.read_address1 === 0.U,
    // 条件成立（读 x0）时输出 0：不管 registers(0) 里存了什么，读 x0 永远得 0，
    // 这是 x0 恒 0 的第二重保证，与写口丢弃互为双保险。
    0.U,
    // 条件不成立时输出 registers(read_address1)：按编号从向量里组合读出该寄存器的值，
    // 硬件上是 32 选 1 的多路选择器。
    registers(io.read_address1)
  // Mux 调用结束，读口 1 赋值完成。
  )

  // 读口 2 的输出赋值：与读口 1 完全同构的 Mux 二选一，两个读口互不干扰、可同拍读不同寄存器。
  io.read_data2 := Mux(
    // Mux 条件：读地址 2 是否等于 0。
    io.read_address2 === 0.U,
    // 读 x0 时输出 0（第二重保证对读口 2 同样适用）。
    0.U,
    // 否则输出 registers(read_address2)，即 rs2 寄存器的当前值。
    registers(io.read_address2)
  // Mux 调用结束，读口 2 赋值完成。
  )

  // 调试读口输出赋值：同样是 Mux 二选一，逻辑与两个正常读口一致，
  // 只是地址来自外界调试口、结果送回外界观察，不参与程序执行。
  io.debug_read_data := Mux(
    // Mux 条件：调试读地址是否等于 0。
    io.debug_read_address === 0.U,
    // 调试读 x0 时输出 0，与真实语义一致，免得调试时看到假值。
    0.U,
    // 否则输出 registers(debug_read_address)，即被观察寄存器的当前值。
    registers(io.debug_read_address)
  // Mux 调用结束，调试读口赋值完成。
  )
// RegisterFile 类定义结束，文件结束。
}
