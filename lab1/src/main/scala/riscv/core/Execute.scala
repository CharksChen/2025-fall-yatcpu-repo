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

// 执行阶段：按译码给的来源信号选 ALU 的两个操作数，运算结果送访存/写回；
// 同时判断是否跳转并算出跳转目标，反馈给取指模块决定下一拍 PC。
// 输入：指令、PC、rs1/rs2 数据、立即数、两个操作数来源信号。


package riscv.core

import chisel3._
import chisel3.util.{Cat, MuxLookup}
import riscv.Parameters

class Execute extends Module {
  val io = IO(new Bundle {
    val instruction = Input(UInt(Parameters.InstructionWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val reg1_data = Input(UInt(Parameters.DataWidth))
    val reg2_data = Input(UInt(Parameters.DataWidth))
    val immediate = Input(UInt(Parameters.DataWidth))
    val aluop1_source = Input(UInt(1.W))
    val aluop2_source = Input(UInt(1.W))

    val mem_alu_result = Output(UInt(Parameters.DataWidth))
    // if_ 前缀：送回取指模块（InstructionFetch）决定下一拍 PC
    val if_jump_flag = Output(Bool())
    val if_jump_address = Output(UInt(Parameters.DataWidth))
  })

  // 切出选运算/判跳转要用的字段（rd、uimm 本模块未用）
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val uimm = io.instruction(19, 15)

  // ALU 只管算，ALUControl 只管按 opcode/funct3/funct7 选运算
  val alu = Module(new ALU)
  val alu_ctrl = Module(new ALUControl)

  alu_ctrl.io.opcode := opcode
  alu_ctrl.io.funct3 := funct3
  alu_ctrl.io.funct7 := funct7

  // 【重点】lab1 补全三根线：ALU 功能转接 ALUControl 的输出；op1 按
  // aluop1_source 在 PC 与 rs1 间选（auipc/jal/B 型用 PC 算目标地址），
  // op2 按 aluop2_source 在立即数与 rs2 间选（只有 R 型用 rs2）。
  alu.io.func := alu_ctrl.io.alu_funct

  alu.io.op1 := Mux(
    io.aluop1_source === ALUOp1Source.InstructionAddress,
    io.instruction_address,
    io.reg1_data
  )
  alu.io.op2 := Mux(io.aluop2_source === ALUOp2Source.Immediate,
    io.immediate,
    io.reg2_data
  )


  // ALU 结果兼作访存地址（load/store）与写回候选值
  io.mem_alu_result := alu.io.result

  // 跳转条件：jal/jalr 无条件跳；B 型按 funct3 比较 rs1/rs2（有符号/无符号别混）
  io.if_jump_flag := opcode === Instructions.jal ||
    (opcode === Instructions.jalr) ||
    (opcode === InstructionTypes.B) && MuxLookup(
      funct3,
      false.B,
      IndexedSeq(
        InstructionsTypeB.beq -> (io.reg1_data === io.reg2_data),
        InstructionsTypeB.bne -> (io.reg1_data =/= io.reg2_data),
        InstructionsTypeB.blt -> (io.reg1_data.asSInt < io.reg2_data.asSInt),
        InstructionsTypeB.bge -> (io.reg1_data.asSInt >= io.reg2_data.asSInt),
        InstructionsTypeB.bltu -> (io.reg1_data.asUInt < io.reg2_data.asUInt),
        InstructionsTypeB.bgeu -> (io.reg1_data.asUInt >= io.reg2_data.asUInt)

      )
    )
  // 跳转目标：jalr 用 rs1+立即数，其余（jal/B 型）用 PC+立即数
  io.if_jump_address := io.immediate + Mux(opcode === Instructions.jalr, io.reg1_data, io.instruction_address)
}
