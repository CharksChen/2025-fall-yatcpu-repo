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
ALUControl：纯组合译码，把 opcode/funct3/funct7 映射为 ALU 的 func。
只决定“做哪种运算”；操作数从哪来由 InstructionDecode 的 source 信号决定。
接口：入 opcode/funct3/funct7 三个指令字段，出 alu_funct 给 ALU。
邻居：Execute 把指令字段切出来喂给它，InstructionDecode 另行决定操作数来源；
两者分工是“算什么”与“拿什么算”，合起来才是一条指令的执行语义。
纯组合译码、无状态；未识别的 opcode 默认 zero，ALU 输出 0 不写坏寄存器
（是否写 rd 由 ID 的 reg_write_enable 决定，不靠这里兜底）。
验收问：为什么 add 和 sub 只靠 funct7 的一位区分？
答：两者 opcode/funct3 相同，规范用 funct7[5] 区分（0=add，1=sub）。
*/
package riscv.core

import chisel3._
import chisel3.util._

// 译码分两层：先 switch opcode 分大类，I/R 型再用 MuxLookup 按 funct3 细分；
// MuxLookup 本质是查表多路选择，表里没列的 funct3 走默认值 zero。
class ALUControl extends Module {
  val io = IO(new Bundle {
    val opcode = Input(UInt(7.W))
    val funct3 = Input(UInt(3.W))
    val funct7 = Input(UInt(7.W))

    val alu_funct = Output(ALUFunctions())
  })

  // 先给默认值保证所有 opcode 都有确定的 func 输出，避免锁存器；
  // CSR、fence、ecall 等不走 ALU 的指令就停在这个默认值上。
  // 默认 zero（ALU 输出 0）；未列出的 opcode（如 fence、CSR）走这里。
  io.alu_funct := ALUFunctions.zero

  switch(io.opcode) {
    // I 型（立即数运算）：funct3 直接决定运算，如 addi/andi/ori；
    // 操作数 op2 是符号扩展后的立即数，由 Execute 按 ID 的来源信号选好。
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
          // sri 是右移的统称：srli 与 srai 的 funct3 相同，靠 funct7[5]
          // 区分逻辑/算术右移；移位量在立即数低 5 位，ALU 那边已截取。
          InstructionsTypeI.sri -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl) // funct7[5]=1 为 srai，0 为 srli
        ),
      )
    }
    // R 型（寄存器-寄存器运算）：与 I 型同 funct3 编码，区别只在 op2
    // 来自 rs2 而非立即数；M 扩展乘除法与 R 型共用 opcode，本 lab 未实现，
    // funct7 只看 bit5，所以 mul 等指令在这里不会被正确译码。
    is(InstructionTypes.RM) {
      io.alu_funct := MuxLookup(
        io.funct3,
        ALUFunctions.zero,
        IndexedSeq(
          // add/sub 共用 funct3=000，funct7[5] 是唯一区别位；
          // 这也是为什么译码必须同时看 funct7，不能只看 opcode+funct3。
          InstructionsTypeR.add_sub -> Mux(io.funct7(5), ALUFunctions.sub, ALUFunctions.add), // funct7[5]=1 为 sub，0 为 add
          InstructionsTypeR.sll -> ALUFunctions.sll,
          InstructionsTypeR.slt -> ALUFunctions.slt,
          InstructionsTypeR.sltu -> ALUFunctions.sltu,
          InstructionsTypeR.xor -> ALUFunctions.xor,
          InstructionsTypeR.or -> ALUFunctions.or,
          InstructionsTypeR.and -> ALUFunctions.and,
          // R 型右移同理：srl/sra 靠 funct7[5] 分，移位量取 rs2 低 5 位。
          InstructionsTypeR.sr -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl)
        ),
      )
    }
    // 下面七类指令统一选 add 的原因：它们需要的都是“基址+偏移”式加法，
    // 区别只在 Execute 选的操作数（PC 还是 rs1、立即数还是 0）不同，
    // 所以译码简单、加法器复用，这是单周期设计省硬件的常见手法。
    // 以下指令不做真正的算术运算，借 ALU 的 add 算地址/目标：
    // B/jal 算 PC+偏移，L/S/jalr 算基址+偏移，lui 算 0+立即数，auipc 算 PC+立即数。
    // 分支：ALU 算 PC+偏移得到目标地址，跳不跳由 Execute 比较 rs1/rs2 决定，
    // 两件事并行算、互不等待，单周期内同时完成。
    is(InstructionTypes.B) {
      io.alu_funct := ALUFunctions.add
    }
    // load/store：ALU 算 rs1+偏移得到访存地址，送 MEM 级访问 RAM/MMIO；
    is(InstructionTypes.L) {
      io.alu_funct := ALUFunctions.add
    }
    is(InstructionTypes.S) {
      io.alu_funct := ALUFunctions.add
    }
    // jal 算 PC+偏移、jalr 算 rs1+偏移，目标地址送取指模块改 PC，
    // 同时 WB 把 PC+4 写回 rd 作为返回地址，两条通路各走各的。
    is(Instructions.jal) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.jalr) {
      io.alu_funct := ALUFunctions.add
    }
    // lui 把立即数装入高 20 位：ID 强制 rs1 读 x0，ALU 算 0+立即数；
    // auipc 算 PC+立即数，用于构造与位置无关的地址。
    is(Instructions.lui) {
      io.alu_funct := ALUFunctions.add
    }
    is(Instructions.auipc) {
      io.alu_funct := ALUFunctions.add
    }
  }
}
