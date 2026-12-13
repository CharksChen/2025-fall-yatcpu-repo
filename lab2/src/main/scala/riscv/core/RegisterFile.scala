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
文件头说明（lab2 版：与 lab1 的寄存器堆本体完全相同，区别只在文件末尾多了一段
  注释掉的旁路写法，以及多导入了 chisel3.util）
角色：通用寄存器堆，保存 x0 到 x31 共 32 个 32 位寄存器。两组合读口、一同步写口、
  一调试读口；x0 恒为 0（写丢弃、读返回 0）。注意它和 CSR 寄存器组是两套东西：
  这里 5 位地址、32 个；CSR 那边 12 位地址，存 mstatus、mtvec 等控制状态。
输入输出：输入 write_enable、write_address（5 位 rd）、write_data（32 位）、
  read_address1/2（5 位 rs1/rs2）、debug_read_address（5 位）；
  输出 read_data1/2、debug_read_data（各 32 位）。
与邻居的连接：读地址来自译码的 rs1/rs2 字段，数据送 Execute；写使能/写地址来自译码，
  写数据来自 WriteBack（lab2 还可能选 CSR 旧值写回 rd）；调试口经 CPUBundle 通外界，
  在 lab2 里改名为 regs_debug_* 以区别于 CSR 调试口，但本模块端口名没变。
验收可能问：
  问：文件末尾注释掉的 MuxCase 代码是干什么的？答：那是写旁路（forwarding）写法：
      同拍读的地址等于写的地址时直接返回待写数据；单周期 CPU 本拍写、下一拍读，
      不需要旁路，所以注释掉没启用，流水线 CPU 才需要。
  问：x0 恒 0 怎么保证？答：双重保证，写地址 0 不写、读地址 0 用 Mux 返回 0。
  问：读、写时序区别？答：读组合、立刻出数；写同步、时钟沿生效。
  问：和 CSR 寄存器组区别？答：这里存程序数据、5 位地址；CSR 存控制状态、12 位地址。
*/

/*
通用寄存器堆x0..x31：5位地址；不同于12位地址的CSR。x0永远读出0，写入会被丢弃。
*/
// 包声明：riscv.core 包。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、端口方向、RegInit、VecInit、Mux、when 来自这里。
import chisel3._
// 导入 Chisel 工具库：当前启用的代码其实用不到 util（Mux 在核心库），
// 只有文件末尾注释掉的 MuxCase 写法才需要它；保留导入不影响功能。
import chisel3.util._
// 导入 riscv 包的 Parameters：寄存器个数与各位宽要用它。
import riscv.Parameters

// 定义对象 Registers，继承 Scala 普通 Enumeration（不是 ChiselEnum）：
// 给 32 个寄存器起 ABI 名字作编号对照，不生成硬件，其它文件也没引用它。
object Registers extends Enumeration {
  // 枚举值类型别名 Register：Scala Enumeration 固定写法。
  type Register = Value
  // zero 是第 0 个枚举值，即 x0，恒为 0。
  val zero,
  // ra 是 x1（返回地址）、sp 是 x2（栈指针）、gp 是 x3（全局指针）、tp 是 x4（线程指针）。
  ra, sp, gp, tp,
  // t0、t1、t2 是 x5、x6、x7（临时寄存器）；fp 是 x8（帧指针，也叫 s0）。
  t0, t1, t2, fp,
  // s1 是 x9（保存寄存器）。
  s1,
  // a0 到 a7 是 x10 到 x17（函数参数/返回值寄存器）。
  a0, a1, a2, a3, a4, a5, a6, a7,
  // s2 到 s11 是 x18 到 x27（保存寄存器）。
  s2, s3, s4, s5, s6, s7, s8, s9, s10, s11,
  // t3 到 t6 是 x28 到 x31（临时寄存器）。等号右边的 Value 表示前面名字都是枚举值，
  // 按顺序编号 0 到 31，对应 x0 到 x31。
  t3, t4, t5, t6 = Value
// Registers 枚举定义结束。
}

// 定义类 RegisterFile 继承 Module：寄存器堆硬件模块。
class RegisterFile extends Module {
  // 声明接口 io：IO 把匿名 Bundle 变成模块端口。
  val io = IO(new Bundle {
    // 输入 write_enable，1 位：写使能，译码产生；不写 rd 的指令（store、分支等）为 0。
    // lab2 中 CSR 指令也要写 rd（写回 CSR 旧值），同样靠这个使能。
    val write_enable = Input(Bool())
    // 输入 write_address，5 位：写哪个寄存器，即 rd 字段 [11:7]。
    val write_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输入 write_data，32 位：WriteBack 选好的写回数据（ALU 结果、内存数据、CSR 旧值或 PC 加 4）。
    val write_data = Input(UInt(Parameters.DataWidth))

    // 输入 read_address1，5 位：rs1 编号（指令 [19:15]）。lui 时译码强制为 0 借 x0 的 0。
    val read_address1 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输入 read_address2，5 位：rs2 编号（指令 [24:20]）。
    val read_address2 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输出 read_data1，32 位：rs1 的值，组合读出送 Execute。
    val read_data1 = Output(UInt(Parameters.DataWidth))
    // 输出 read_data2，32 位：rs2 的值，组合读出送 Execute 和 MemoryAccess。
    val read_data2 = Output(UInt(Parameters.DataWidth))

    // 输入 debug_read_address，5 位：调试看哪个通用寄存器。模块端口名与 lab1 相同，
    // 只是 CPUBundle 对外改名为 regs_debug_read_address。
    val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    // 输出 debug_read_data，32 位：调试读出的数据。
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  // 接口定义结束。
  })
  // （原注释扩写）下面定义寄存器堆本体：32 个 32 位寄存器，复位全 0。
  // 32个32位寄存器，复位为0；写在时钟沿生效。
  // RegInit 加 VecInit 加 Seq.fill 一行定义 32 个 32 位寄存器并复位为 0：
  // Seq.fill(32)(0.U(32 位)) 生成 32 个初值，VecInit 做成向量，RegInit 做成寄存器组。
  // registers(编号) 读写某一个；写在时钟沿生效，读是组合的。复位全 0 是实现方便，
  // RISC-V 只规定 x0 为 0。
  val registers = RegInit(VecInit(Seq.fill(Parameters.PhysicalRegisters)(0.U(Parameters.DataWidth))))

  // （原注释扩写）写口条件：使能为 1 且写地址非 0 才写，见下面两层 when。
  // 只有write_enable且写地址不是0才更新寄存器。
  // when(!reset.asBool)：非复位状态才允许写。reset 是 Module 隐含复位端口，
  // asBool 转成 Bool 参与运算；与 RegInit 复位值构成双保险。
  when(!reset.asBool) {
    // 内层 when：write_enable 为 1 且 write_address 不等于 0 才写。
    // 不等号写法是等号加斜杠加等号；写 x0 在这里被丢弃，是 x0 恒 0 的第一重保证。
    when(io.write_enable && io.write_address =/= 0.U) {
      // 把 write_data 存入编号为 write_address 的寄存器，时钟沿生效；
      // 硬件上是译码选中 32 个寄存器之一写入，其余保持。下一条指令才能读到新值。
      registers(io.write_address) := io.write_data
    // 内层 when 结束。
    }
  // 外层 when 结束：复位中、使能为 0、写 x0 三种情况都不写。
  }

  // （原注释扩写）读口 1：组合读，读 x0 返回 0，见下面 Mux。
  // rs1组合读口；读x0直接返回0。
  // 读口 1 输出用 Mux(条件, 真值, 假值) 二选一，纯组合、地址变输出立刻变。
  io.read_data1 := Mux(
    // Mux 条件：读地址 1 是否等于 0。三个等号是 Chisel 硬件相等比较，生成比较器。
    io.read_address1 === 0.U,
    // 读 x0 时输出 0：x0 恒 0 的第二重保证。
    0.U,
    // 否则输出 registers(read_address1)，32 选 1 多路选择器组合读出。
    registers(io.read_address1)
  // Mux 结束，读口 1 赋值完成。
  )

  // （原注释扩写）读口 2 与读口 1 同构，可同拍独立读另一个寄存器。
  // rs2组合读口，与rs1可同时独立读取。
  // 读口 2 输出同样用 Mux 二选一。
  io.read_data2 := Mux(
    // Mux 条件：读地址 2 是否等于 0。
    io.read_address2 === 0.U,
    // 读 x0 时输出 0。
    0.U,
    // 否则输出 registers(read_address2)。
    registers(io.read_address2)
  // Mux 结束，读口 2 赋值完成。
  )

  // 调试读口输出同样用 Mux 二选一，地址来自外界、结果送回外界，不参与执行。
  io.debug_read_data := Mux(
    // Mux 条件：调试读地址是否等于 0。
    io.debug_read_address === 0.U,
    // 调试读 x0 时输出 0。
    0.U,
    // 否则输出 registers(debug_read_address)。
    registers(io.debug_read_address)
  // Mux 结束，调试读口赋值完成。
  )
// 下面整段是注释掉的备选写法（每行行首双斜杠，编译器完全忽略，不生成硬件）：
// 它用 MuxCase 实现写旁路——同拍读地址等于写地址且写使能时，直接返回待写数据，
// 解决“刚写完马上读到旧值”的问题。单周期 CPU 一拍一条指令、本拍写下一拍才读，
// 时钟沿已把新值存好，所以不需要旁路；流水线 CPU（lab3）多条指令重叠才需要。
// 验收若问：答“这是预留的旁路写法，本实验未启用，启用与否功能都正确”。
// MuxCase 语义：给一个默认值和一串条件到值的键值对，按顺序第一个成立的条件胜出。
//  io.read_data1 := MuxCase(
//    registers(io.read_address1),
//    IndexedSeq(
//      (io.read_address1 === 0.U) -> 0.U,
//      (io.read_address1 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.read_data2 := MuxCase(
//    registers(io.read_address2),
//    IndexedSeq(
//      (io.read_address2 === 0.U) -> 0.U,
//      (io.read_address2 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.debug_read_data := MuxCase(
//    registers(io.debug_read_address),
//    IndexedSeq(
//      (io.debug_read_address === 0.U) -> 0.U,
//      (io.debug_read_address === io.write_address && io.write_enable) -> io.write_data
//    )
//  )

// RegisterFile 类定义结束，文件结束。
}
