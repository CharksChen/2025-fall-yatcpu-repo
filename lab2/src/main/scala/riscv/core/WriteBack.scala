// Copyright 2022 Canbin Huang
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
文件头说明（lab2 版，与 lab1 的区别：多了 CSR 旧值这一路写回来源）
角色：写回模块，纯组合的四选一多路选择器：按译码的选择信号，从 ALU 结果、
  内存数据、CSR 旧值、PC 加 4 中挑一个写进 rd。只选数据，不决定写不写、写到哪。
输入输出：输入 instruction_address（当前 PC）、alu_result、memory_read_data、
  csr_read_data（CSR 旧值，lab2 新增）、regs_write_source（2 位选择信号）；
  输出 regs_write_data（选好的写回数据）。
选择编码（RegWriteSource，定义在 InstructionDecode.scala）：0 等于 ALU 结果（默认），
  1 等于内存数据（load），2 等于 CSR 旧值（CSR 指令），3 等于 PC 加 4（jal、jalr）。
  2 位编码四种来源正好用满。
关键区分（验收重点）：CSR 指令有两条数据通路别混——旧 CSR 值经本模块写回通用寄存器 rd；
  新 CSR 值由 Execute 计算、直接写回 CSR 寄存器组，不经过本模块。本模块处理的是前者。
  例：csrrw rd, mstatus, rs1 的语义是 rd 等于 mstatus 旧值、mstatus 等于 rs1 的值，
  两件事同拍发生、互不干扰。
与邻居的连接：选择信号来自译码；CSR 旧值来自 CSR 寄存器组的读口（同时也送 Execute
  算新值）；输出接通用寄存器堆写口。
验收可能问：
  问：CSR 指令写回 rd 的是旧值还是新值？答：旧值，这是 RISC-V 规定：先把 CSR 原值
      读出来给 rd，再把新值写进 CSR；本模块选的就是旧值那一路。
  问：新 CSR 值走哪条路？答：Execute 算出后经 CPU 连线直接送 CSR 寄存器组写口，
      不经过 WriteBack。
  问：jal 为什么选 PC 加 4？答：存返回地址，返回时跳回 jal 的下一条指令。
  问：选择信号 2 位为什么够？答：四种来源，2 位正好编码四种。
*/

/*
Lab2新增CSR写回来源。两条路径一定区分：旧CSR值→通用rd；新CSR值→CSR寄存器组。这里处理前者。
*/
// 包声明：riscv.core 包，与译码同包，可直接引用 RegWriteSource 编码。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、端口方向、UInt 来自这里。
import chisel3._
// 导入 Chisel 工具库：MuxLookup 查表选择器在 chisel3.util 里。
import chisel3.util._
// 导入 riscv 包的 Parameters：端口位宽要用它。
import riscv.Parameters

// 定义类 WriteBack 继承 Module：写回模块，纯组合逻辑、无寄存器。
class WriteBack extends Module {
  // 声明接口 io：IO 把 Bundle 变成模块端口（new Bundle() 带空括号与不带效果相同）。
  val io = IO(new Bundle() {
    // 输入 instruction_address，32 位：当前 PC，来自取指模块，用于算 PC 加 4 返回地址。
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    // 输入 alu_result，32 位：Execute 的 ALU 结果，算术指令写回它；load 时它是地址不写回。
    val alu_result = Input(UInt(Parameters.DataWidth))
    // 输入 memory_read_data，32 位：MemoryAccess 读回并扩展好的内存数据，load 指令写回它。
    val memory_read_data = Input(UInt(Parameters.DataWidth))
    // 输入 regs_write_source，2 位：来源选择信号，译码产生。编码 0 等于 ALU、1 等于内存、
    // 2 等于 CSR 旧值、3 等于 PC 加 4。
    val regs_write_source = Input(UInt(2.W))
    // 输入 csr_read_data，32 位（lab2 新增）：CSR 寄存器组读出的旧值。
    // CSR 指令时它被选作写回 rd 的数据；同一旧值还送 Execute 去算新 CSR 值。
    // 非 CSR 指令时该输入是什么无所谓，不会被选中。
    val csr_read_data = Input(UInt(Parameters.DataWidth))
    // 输出 regs_write_data，32 位：选好的写回数据，接通用寄存器堆 write_data。
    // 写不写、写到哪个 rd 由译码的使能和地址决定，本模块只管数据。
    val regs_write_data = Output(UInt(Parameters.DataWidth))
  // 接口定义结束。
  })
  // （原注释扩写）下面按选择信号四选一：ALU 结果、内存数据、CSR 旧值、PC 加 4。
  // 根据ID控制信号选择ALU结果、访存结果、CSR旧值或PC+4写回rd。
  // 输出赋值用 MuxLookup 查表：MuxLookup(键, 默认值, 键值对表)，纯组合多路选择，
  // 键命中哪行输出哪行值，都不命中输出默认值。
  io.regs_write_data := MuxLookup(
    // 查找键：regs_write_source（2 位选择信号）。
    io.regs_write_source,
    // 默认值 alu_result：编码 0（ALUResult）走默认，算术、lui、auipc 等指令写回 ALU 结果。
    // 四种编码已被默认加表中三行全覆盖，默认值同时也是编码 0 的正式通路。
    io.alu_result,
    // IndexedSeq 键值对表开始：左边用 RegWriteSource 命名常量表示编码，右边是对应数据。
    IndexedSeq(
      // 编码 1（Memory）-> memory_read_data：load 指令写回内存数据，ALU 结果只是地址。
      RegWriteSource.Memory -> io.memory_read_data,
      // 编码 2（CSR，lab2 新增）-> csr_read_data：CSR 指令把 CSR 旧值写回 rd。
      // 再强调：写回 rd 的是旧值；新值由 Execute 算好直接写 CSR 寄存器组，不经这里。
      RegWriteSource.CSR -> io.csr_read_data,
      // 编码 3（NextInstructionAddress）-> instruction_address 加 4：jal、jalr 存返回地址。
      // 行尾逗号是 Scala 允许的尾随逗号，方便增删行，不影响语义。
      RegWriteSource.NextInstructionAddress -> (io.instruction_address + 4.U),
    // 键值对表结束。
    )
  // MuxLookup 调用结束，四选一赋值完成。
  )
// WriteBack 类定义结束，文件结束。
}
