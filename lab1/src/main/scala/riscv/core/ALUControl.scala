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
// 输入是 Execute 从指令里切出的 opcode[6:0]/funct3[14:12]/funct7[31:25] 三个字段，
// 输出 alu_funct 直接连到 ALU 的 func。纯组合逻辑、无状态。
// 译码分两级：先看 opcode 分大类（I 型/R 型/其余），I/R 型再看 funct3 细分，
// 个别指令（sub、sra）还要看 funct7 第 5 位才能和 add、srl 区分开。
// 为什么单独拆一个模块：把“选运算”的查表逻辑与“做运算”的 ALU 分开，
// 两边都更易测；Execute 只负责接线，不掺译码细节。
// 【问答】问：load 指令为什么让 ALU 做加法？答：访存地址=rs1+偏移，
// ALU 算出的结果就是地址，所以 L/S 型都映射成 add。

package riscv.core

import chisel3._
import chisel3.util._

// 端口位宽即指令字段位宽：opcode 7 位、funct3 3 位、funct7 7 位。
class ALUControl extends Module {
  val io = IO(new Bundle {
    // opcode 是指令最低 7 位，决定指令大类；funct3/funct7 在类内再细分。
    val opcode = Input(UInt(7.W))
    val funct3 = Input(UInt(3.W))
    val funct7 = Input(UInt(7.W))

    // 输出是 ALUFunctions 枚举，与 ALU 的 func 同类型，接线时类型对齐。
    val alu_funct = Output(ALUFunctions())
  })

  // 先给默认值再用 switch 覆盖：保证任何输入下输出都有驱动，不会悬空；
  // 未识别 opcode（如 fence、CSR 在 lab1）落到 zero，ALU 输出 0、无副作用。
  // 默认 zero，未识别的 opcode 不产生有效运算
  io.alu_funct := ALUFunctions.zero

  // switch 按 opcode 分派；每个 is 分支是一类指令的运算选择规则。
  switch(io.opcode) {
    // MuxLookup 是查表选择器：拿 funct3 去表里匹配，命中给对应运算，
    // 未命中给默认值 zero。表里每行是 funct3 编码 -> ALU 功能的映射。
    // I 型：funct3 决定运算，右移类再看 funct7[5] 分算术/逻辑
    is(InstructionTypes.I) {
      io.alu_funct := MuxLookup(
        io.funct3,
        ALUFunctions.zero,
        IndexedSeq(
          // I 型八条：addi/slli/slti/sltiu/xori/ori/andi 直接一一对应，
          // 只有右移 sri 一行要再分：funct7[5]=1 是 srai（算术），否则 srli。
          // 注意移位类指令的立即数里含 funct7 字段，移位量在低 5 位，
          // ALU 只取 op2 低 5 位，所以立即数高位是什么不影响移位结果。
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
    // R 型与 I 型共用同一套 funct3 编码规律，只是操作数都来自寄存器；
    // 差别在 funct3=000 时：funct7[5]=1 是 sub、=0 是 add（I 型无此区分）。
    // R 型：同理；未区分 M 扩展（funct7=0000001），乘除指令会被当普通 R 型译码
    is(InstructionTypes.RM) {
      io.alu_funct := MuxLookup(
        io.funct3,
        ALUFunctions.zero,
        IndexedSeq(
          // 两处 Mux 都是“funct7[5] 二选一”：这是 RISC-V 编码的巧妙之处，
          // sub/sra 与 add/srl 只差 funct7 的这一位，硬件一个 Mux 就分开。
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
    // 这七类指令的共同点：ALU 的活儿都是把两个数加起来，区别只在操作数
    // 来源（译码的来源信号决定）和结果用途（地址/目标/写回值）。
    // B 型也做加法算跳转目标，但“跳不跳”由 Execute 比较 rs1/rs2 决定，
    // 不要把 ALU 结果当分支条件——它算的是目标地址，不是比较结果。
    // lui 的 op1 被译码强制成 x0（读出 0），所以 0+立即数就是立即数本身。
    // 以下都只需加法：B/jal/auipc 算 PC+立即数，L/S/jalr 算基址+偏移，lui 算 0+立即数
    // 逐类写出而不是合并成一个条件：与指令分类一一对应，验收时好对照。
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
