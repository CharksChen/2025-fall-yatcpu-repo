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

// ALU 控制：根据 opcode/funct3/funct7 查表，输出 ALU 要执行的功能 alu_funct。
// 由 Execute 实例化；它只决定“做什么运算”，操作数选谁由译码的来源信号决定。

package riscv.core

import chisel3._
import chisel3.util._

class ALUControl extends Module {
  val io = IO(new Bundle {
    val opcode = Input(UInt(7.W))
    val funct3 = Input(UInt(3.W))
    val funct7 = Input(UInt(7.W))

    val alu_funct = Output(ALUFunctions())
  })

  // 默认 zero，未识别的 opcode 不产生有效运算
  io.alu_funct := ALUFunctions.zero

  switch(io.opcode) {
    // I 型：funct3 决定运算，右移类再看 funct7[5] 分算术/逻辑
    is(InstructionTypes.I) {
      io.alu_funct := MuxLookup(
        io.funct3,
        ALUFunctions.zero,
        IndexedSeq(
          InstructionsTypeI.addi -> ALUFunctions.add,
          InstructionsTypeI.slli -> ALUFunctions.sll,
          InstructionsTypeI.slti -> ALUFunctions.slt,
          InstructionsTypeI.sltiu -> ALUFunctions.sltu,
          InstructionsTypeI.xori -> ALUFunctions.xor,
          InstructionsTypeI.ori -> ALUFunctions.or,
          InstructionsTypeI.andi -> ALUFunctions.and,
          InstructionsTypeI.sri -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl) // funct7[5]=1 是 srai，否则 srli
        ),
      )
    }
    // R 型：同理；未区分 M 扩展（funct7=0000001），乘除指令会被当普通 R 型译码
    is(InstructionTypes.RM) {
      io.alu_funct := MuxLookup(
        io.funct3,
        ALUFunctions.zero,
        IndexedSeq(
          InstructionsTypeR.add_sub -> Mux(io.funct7(5), ALUFunctions.sub, ALUFunctions.add), // funct7[5]=1 是 sub，否则 add
          InstructionsTypeR.sll -> ALUFunctions.sll,
          InstructionsTypeR.slt -> ALUFunctions.slt,
          InstructionsTypeR.sltu -> ALUFunctions.sltu,
          InstructionsTypeR.xor -> ALUFunctions.xor,
          InstructionsTypeR.or -> ALUFunctions.or,
          InstructionsTypeR.and -> ALUFunctions.and,
          InstructionsTypeR.sr -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl) // funct7[5]=1 是 sra，否则 srl
        ),
      )
    }
    // 以下都只需加法：B/jal/auipc 算 PC+立即数，L/S/jalr 算基址+偏移，lui 算 0+立即数
    is(InstructionTypes.B) {
      io.alu_funct := ALUFunctions.add
    }
    is(InstructionTypes.L) {
      io.alu_funct := ALUFunctions.add
    }
    is(InstructionTypes.S) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.jal) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.jalr) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.lui) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.auipc) {
      io.alu_funct := ALUFunctions.add
    }
  }
}
