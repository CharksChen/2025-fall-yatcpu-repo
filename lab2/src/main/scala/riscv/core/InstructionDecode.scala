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
InstructionDecode：译码级。前半是编码常量表（opcode/funct3 等），后半是译码模块。
模块从 32 位指令中切出字段、拼出立即数，并产生控制信号：操作数来源、访存使能、
写回来源与写使能。Lab2 新增 CSR 指令（opcode=0x73）：读 CSR 旧值写回 rd，
新值由 Execute 计算后写入 CSR 寄存器组；ecall/mret 同属此 opcode，由 CLINT 整字匹配识别。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// 各指令大类的 opcode；RM 表示 R 型与 M 扩展共用同一 opcode，靠 funct7 区分。
object InstructionTypes {
  val L = "b0000011".U
  val I = "b0010011".U
  val S = "b0100011".U
  val RM = "b0110011".U
  val B = "b1100011".U
}

object Instructions {
  val lui = "b0110111".U
  val nop = "b0000001".U
  val jal = "b1101111".U
  val jalr = "b1100111".U
  val auipc = "b0010111".U
  val csr = "b1110011".U
  val fence = "b0001111".U
}

object InstructionsTypeL {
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
}

object InstructionsTypeB {
  val beq = "b000".U
  val bne = "b001".U
  val blt = "b100".U
  val bge = "b101".U
  val bltu = "b110".U
  val bgeu = "b111".U
}

// 六种CSR运算：001/010/011使用rs1，101/110/111使用5位立即数zimm。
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
}

object ALUOp2Source {
  val Register = 0.U(1.W)
  val Immediate = 1.U(1.W)
}

// CSR新增写回数据源，选择CSR旧值供普通寄存器rd写入。
object RegWriteSource {
  val ALUResult = 0.U(2.W)
  val Memory = 1.U(2.W)
  val CSR = 2.U(2.W)
  val NextInstructionAddress = 3.U(2.W)
}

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
    val csr_reg_write_enable = Output(Bool())
    val csr_reg_address = Output(UInt(Parameters.DataWidth))
  })
  // RISC-V 固定字段位置：opcode[6:0]、rd[11:7]、funct3[14:12]、rs1/zimm[19:15]、
  // rs2[24:20]、funct7[31:25]；CSR 地址复用 [31:20]。
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val rs1 = io.instruction(19, 15)
  val rs2 = io.instruction(24, 20)

  // lui 的 rs1 读地址强制为 x0，使 ALU 算 0+立即数；CSR 立即数指令仍给出 rs1 地址，
  // 但 Execute 用指令里的 zimm，而不是该读口的数据。
  io.regs_reg1_read_address := Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1)
  io.regs_reg2_read_address := rs2
  // 立即数拼装：各格式的立即数字段在指令中位置不同，这里统一重组为 32 位。
  // I/L/jalr 型取 inst[31:20] 符号扩展（写法上 Fill(21, 符号位) 接 inst[30:20]，避免符号位重复）；
  // S 型拆在 inst[31:25] 与 inst[11:7]；B/J 型字段更分散且最低位恒为 0（偏移按 2 字节对齐）；
  // U 型（lui/auipc）取高 20 位左移 12 位，不做符号扩展。未列出的 opcode 走默认的 I 型扩展。
  // CSR 的 zimm 不走这里，Execute 直接从指令提取。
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
  // 操作数来源：auipc/分支/jal 的 op1 取 PC（算 PC+偏移），其余取 rs1；
  // op2 只有 R 型取 rs2，其余取立即数。
  io.ex_aluop1_source := Mux(
    opcode === Instructions.auipc || opcode === InstructionTypes.B || opcode === Instructions.jal,
    ALUOp1Source.InstructionAddress,
    ALUOp1Source.Register
  )
  io.ex_aluop2_source := Mux(
    opcode === InstructionTypes.RM,
    ALUOp2Source.Register,
    ALUOp2Source.Immediate
  )
  io.memory_read_enable := opcode === InstructionTypes.L
  io.memory_write_enable := opcode === InstructionTypes.S
  // CSR指令把CSR旧值写回通用寄存器，所以WB应选择RegWriteSource.CSR。
  io.wb_reg_write_source := MuxLookup(
    opcode,
    RegWriteSource.ALUResult,
    IndexedSeq(
      InstructionTypes.L -> RegWriteSource.Memory,
      Instructions.jal -> RegWriteSource.NextInstructionAddress,
      Instructions.jalr -> RegWriteSource.NextInstructionAddress,
      Instructions.csr -> RegWriteSource.CSR
    )
  )
  // 只有带 rd 的指令才写通用寄存器，S/B 型不写。CSR opcode 含 ecall/mret，
  // 其 rd 字段为 0，写 x0 会被寄存器堆丢弃。
  io.reg_write_enable := (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) ||
    (opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) ||
    (opcode === Instructions.jal) || (opcode === Instructions.jalr) || (opcode === Instructions.csr)
  io.reg_write_address := io.instruction(11, 7)
  // CSR独立编址为12位，与MMIO内存地址完全不同。
  io.csr_reg_address := io.instruction(31,20)
  // 教学实现仅按6种funct3允许CSR写入；尚未完整区分rs1=x0/zimm=0的无写副作用规则。
  io.csr_reg_write_enable := (opcode === Instructions.csr) && (
    funct3 === InstructionsTypeCSR.csrrw || funct3 === InstructionsTypeCSR.csrrwi ||
      funct3 === InstructionsTypeCSR.csrrs || funct3 === InstructionsTypeCSR.csrrsi ||
      funct3 === InstructionsTypeCSR.csrrc || funct3 === InstructionsTypeCSR.csrrci
    )
}
