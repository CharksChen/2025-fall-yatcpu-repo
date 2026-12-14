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

// 译码阶段：纯组合逻辑。文件前半是各类 opcode/funct3 编码常量与控制信号编码；
// InstructionDecode 把指令切字段、拼立即数，并生成全部控制信号：
// 寄存器读地址、立即数、ALU 操作数来源、访存使能、写回来源与写使能。
// 输入只有取指送来的 instruction，输出分别去寄存器堆、Execute、访存和写回。
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

object InstructionTypes {
  val L = "b0000011".U
  val I = "b0010011".U
  val S = "b0100011".U
  val RM = "b0110011".U
  val B = "b1100011".U
} // L=load，I=立即数运算，S=store，RM=R 型寄存器运算，B=分支

object Instructions {
  val lui = "b0110111".U
  val nop = "b0000001".U
  val jal = "b1101111".U
  val jalr = "b1100111".U
  val auipc = "b0010111".U
  val csr = "b1110011".U
  val fence = "b0001111".U
}
// 注意：Instructions.nop=0000001 不是标准 NOP 的 opcode（标准 NOP 是 addi x0,x0,0，opcode=0010011），本文件未用它。
object InstructionsTypeL { // load 的 funct3：区分读多宽、如何扩展
  val lb = "b000".U
  val lh = "b001".U
  val lw = "b010".U
  val lbu = "b100".U
  val lhu = "b101".U
}

object InstructionsTypeI {
  val addi = 0.U
  val slli = 1.U
  val slti = 2.U
  val sltiu = 3.U
  val xori = 4.U
  val sri = 5.U
  val ori = 6.U
  val andi = 7.U
}

object InstructionsTypeS {
  val sb = "b000".U
  val sh = "b001".U
  val sw = "b010".U
}

object InstructionsTypeR {
  val add_sub = 0.U
  val sll = 1.U
  val slt = 2.U
  val sltu = 3.U
  val xor = 4.U
  val sr = 5.U
  val or = 6.U
  val and = 7.U
}

object InstructionsTypeM {
  val mul = 0.U
  val mulh = 1.U
  val mulhsu = 2.U
  val mulhum = 3.U
  val div = 4.U
  val divu = 5.U
  val rem = 6.U
  val remu = 7.U
} // M 扩展 funct3 编码，本 lab 未实现乘除法

object InstructionsTypeB {
  val beq = "b000".U
  val bne = "b001".U
  val blt = "b100".U
  val bge = "b101".U
  val bltu = "b110".U
  val bgeu = "b111".U
}

object InstructionsTypeCSR {
  val csrrw = "b001".U
  val csrrs = "b010".U
  val csrrc = "b011".U
  val csrrwi = "b101".U
  val csrrsi = "b110".U
  val csrrci = "b111".U
}

object InstructionsNop {
  val nop = 0x00000013L.U(Parameters.DataWidth)
}

object InstructionsRet {
  val mret = 0x30200073L.U(Parameters.DataWidth)
  val ret = 0x00008067L.U(Parameters.DataWidth)
}

object InstructionsEnv {
  val ecall = 0x00000073L.U(Parameters.DataWidth)
  val ebreak = 0x00100073L.U(Parameters.DataWidth)
}

object ALUOp1Source {
  val Register = 0.U(1.W)
  val InstructionAddress = 1.U(1.W)
} // op1 来源编码：0=寄存器，1=PC

object ALUOp2Source {
  val Register = 0.U(1.W)
  val Immediate = 1.U(1.W)
} // op2 来源编码：0=寄存器，1=立即数

object RegWriteSource {
  val ALUResult = 0.U(2.W)
  val Memory = 1.U(2.W)
  //val CSR = 2.U(2.W)
  val NextInstructionAddress = 3.U(2.W)
} // 写回来源编码：0=ALU 结果，1=内存数据，3=PC+4（2 预留给 CSR，未启用）

class InstructionDecode extends Module {
  val io = IO(new Bundle {
    val instruction = Input(UInt(Parameters.InstructionWidth))

    val regs_reg1_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth))
    val regs_reg2_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth))
    val ex_immediate = Output(UInt(Parameters.DataWidth))
    val ex_aluop1_source = Output(UInt(1.W))
    val ex_aluop2_source = Output(UInt(1.W))
    val memory_read_enable = Output(Bool())
    val memory_write_enable = Output(Bool())
    val wb_reg_write_source = Output(UInt(2.W))
    val reg_write_enable = Output(Bool())
    val reg_write_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth))
  })
  // 指令字段切片：opcode[6:0]、rd[11:7]、funct3[14:12]、rs1[19:15]、rs2[24:20]、funct7[31:25]
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val rs1 = io.instruction(19, 15)
  val rs2 = io.instruction(24, 20)


  // lui 不读寄存器：rs1 读地址强制为 x0，使 ALU 算 0+立即数
  io.regs_reg1_read_address := Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1)

  io.regs_reg2_read_address := rs2
  // 立即数按格式拼位并符号扩展（Fill 复制符号位、Cat 高位在前）；
  // B/J 型最低位补 0（偏移为 2 的倍数），U 型低 12 位补 0；未匹配默认 I 型格式
  val immediate = MuxLookup(
    opcode,
    Cat(Fill(20, io.instruction(31)), io.instruction(31, 20)),
    IndexedSeq(
      InstructionTypes.I -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)),
      InstructionTypes.L -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)),
      Instructions.jalr -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)),
      InstructionTypes.S -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 25), io.instruction(11, 7)),
      InstructionTypes.B -> Cat(Fill(20, io.instruction(31)), io.instruction(7), io.instruction(30, 25), io.instruction(11, 8), 0.U(1.W)),
      Instructions.lui -> Cat(io.instruction(31, 12), 0.U(12.W)),
      Instructions.auipc -> Cat(io.instruction(31, 12), 0.U(12.W)),
      Instructions.jal -> Cat(Fill(12, io.instruction(31)), io.instruction(19, 12), io.instruction(20), io.instruction(30, 21), 0.U(1.W))
    )
  )



  io.ex_immediate := immediate
  // op1 选 PC 的只有 auipc/B/jal（算 PC+立即数），其余选 rs1
  io.ex_aluop1_source := Mux(
    opcode === Instructions.auipc || opcode === InstructionTypes.B || opcode === Instructions.jal,
    ALUOp1Source.InstructionAddress,
    ALUOp1Source.Register
  )




  // 【重点】lab1 补全以下 4 个控制信号，全部只看 opcode：op2 来源
  // （R 型选 rs2，其余选立即数）、访存使能（L 型读、S 型写，不会同时为真）、
  // 写回来源（load 选内存数据，jal/jalr 选 PC+4 返回地址，其余选 ALU 结果）。



  io.ex_aluop2_source := Mux(
    opcode === InstructionTypes.RM, 
    ALUOp2Source.Register,
    ALUOp2Source.Immediate
  )
  io.memory_read_enable := (opcode === InstructionTypes.L)
  io.memory_write_enable := (opcode === InstructionTypes.S)


  io.wb_reg_write_source := Mux(
    opcode === InstructionTypes.L,
    RegWriteSource.Memory,
    Mux(
      opcode === Instructions.jal || opcode === Instructions.jalr,
      RegWriteSource.NextInstructionAddress,
      RegWriteSource.ALUResult
    )
  )






  // 写寄存器使能：只有产生结果的指令才写（S/B 型不写）
  io.reg_write_enable := (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) ||
    (opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) ||
    (opcode === Instructions.jal) || (opcode === Instructions.jalr)

  io.reg_write_address := io.instruction(11, 7)





}
