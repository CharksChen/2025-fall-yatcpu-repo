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
WriteBack：纯组合多路选择，按 regs_write_source 选一路数据写回通用寄存器 rd。
四路来源：ALU 结果（默认）、访存读出数据、CSR 旧值（Lab2 新增）、PC+4（jal/jalr 的返回地址）。
注意 CSR 新值不走这里，它由 Execute 直接送往 CSR 寄存器组。
接口：入四路候选数据与 ID 给的来源选择信号，出最终写回 rd 的数据。
邻居：数据分别来自 EX 的 ALU 结果、MEM 的访存读数、CSR 的旧值、IF 的 PC；
写使能与目标 rd 由 ID 决定、寄存器堆执行写入，本模块只选数据不决定写不写。
纯组合多路选择、无状态，是单周期数据通路的最后一站。
验收问：CSR 指令写回 rd 的为什么是旧值？
答：规范定义 csrrw/csrrs/csrrc 把 CSR 原值读进 rd、新值写回 CSR，
读-改-写在一拍内原子完成，所以 WB 选旧值、EX 算新值，两路分开走。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// 四路来源对应四类指令的结果：算术/逻辑、load、CSR、jal/jalr 返回地址；
// 来源编码 RegWriteSource 在 InstructionDecode.scala 中定义、由 ID 产生。
class WriteBack extends Module {
  val io = IO(new Bundle() {
    // instruction_address 是当前指令的 PC，jal/jalr 需要 PC+4 作返回地址；
    // alu_result 对 load 是访存地址而非结果，所以 load 不能选这一路。
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val alu_result = Input(UInt(Parameters.DataWidth))
    val memory_read_data = Input(UInt(Parameters.DataWidth))
    val regs_write_source = Input(UInt(2.W))
    val csr_read_data = Input(UInt(Parameters.DataWidth))
    val regs_write_data = Output(UInt(Parameters.DataWidth))
  })
  // MuxLookup 查表：来源编码命中哪行选哪路数据，未列出的编码（0=ALUResult）
  // 走默认值；这样写省一行，且默认路正是最常见的算术结果。
  // MuxLookup 的默认值即 ALUResult（编码 0），故下面只列其余三路。
  io.regs_write_data := MuxLookup(
    io.regs_write_source,
    io.alu_result,
    IndexedSeq(
      // load 选访存读数（已在 MEM 级按 lb/lh/lw 等做过截取与扩展）；
      // CSR 选旧值；jal/jalr 选 PC+4——注意是下一条指令地址，不是跳转目标。
      RegWriteSource.Memory -> io.memory_read_data,
      RegWriteSource.CSR -> io.csr_read_data,
      RegWriteSource.NextInstructionAddress -> (io.instruction_address + 4.U),
    )
  )
}
