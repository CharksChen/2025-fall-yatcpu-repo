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
// 输出：mem_alu_result（访存地址/写回候选）、if_jump_flag 与 if_jump_address
// （反馈取指决定下一拍 PC）。内部实例化 ALU 与 ALUControl 两个子模块。
// 本模块干三件事：选操作数、转接 ALU 运算、判跳转并算目标地址。
// 跳转判断与 ALU 运算并行：比较用 rs1/rs2 原值，不等 ALU 结果，
// 所以分支指令的“跳不跳”和“跳到哪”同周期同时得出。
// 【问答】问：Execute 里有寄存器吗？答：没有，纯组合逻辑；
// 状态只在取指的 PC 和寄存器堆里，这也是单周期能一拍走完的原因。


package riscv.core

import chisel3._
import chisel3.util.{Cat, MuxLookup}
import riscv.Parameters

// 端口分组：上半是七个输入（接线见 CPU.scala 的【重点】），下半是三个输出。
class Execute extends Module {
  val io = IO(new Bundle {
    // 指令字在本模块只用来切 opcode/funct3/funct7，不做完整译码。
    // PC 与 rs1 是 op1 的两个候选，立即数与 rs2 是 op2 的两个候选，
    // 两个 1 位来源信号就是这两个二选一 Mux 的选择端。
    val instruction = Input(UInt(Parameters.InstructionWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val reg1_data = Input(UInt(Parameters.DataWidth))
    val reg2_data = Input(UInt(Parameters.DataWidth))
    val immediate = Input(UInt(Parameters.DataWidth))
    val aluop1_source = Input(UInt(1.W))
    val aluop2_source = Input(UInt(1.W))

    // ALU 结果一个输出两处用：访存拿它当地址，写回拿它当候选数据；
    // 命名 mem_ 前缀只是表明主要去向，不代表写回不能用它。
    val mem_alu_result = Output(UInt(Parameters.DataWidth))
    // if_ 前缀：送回取指模块（InstructionFetch）决定下一拍 PC
    val if_jump_flag = Output(Bool())
    val if_jump_address = Output(UInt(Parameters.DataWidth))
  })

  // 字段切片是纯连线（取指令的某几位），不产生逻辑门，综合时零成本。
  // opcode 定大类、funct3 定子类、funct7[5] 分 add/sub 与 srl/sra。
  // rd/uimm 切出来但 lab1 未用：rd 的写回由译码负责，uimm 是 lab2 CSR
  // 立即数指令的字段（与 rs1 同位置），先留着方便后续扩展。
  // 切出选运算/判跳转要用的字段（rd、uimm 本模块未用）
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val uimm = io.instruction(19, 15)

  // 实例化两个子模块并把字段喂给 ALUControl；它的输出在下面转接给 ALU。
  // ALU 只管算，ALUControl 只管按 opcode/funct3/funct7 选运算
  val alu = Module(new ALU)
  val alu_ctrl = Module(new ALUControl)

  alu_ctrl.io.opcode := opcode
  alu_ctrl.io.funct3 := funct3
  alu_ctrl.io.funct7 := funct7

  // lab1(Execute)

  //补充部分很明显就是补做什么运算、操作数 1、操作数 2

  // 【重点】补全的三根线逐根讲：
  // ① alu.io.func：把 ALUControl 查表得出的运算种类转交给 ALU 执行，
  //    这根线断了 ALU 就永远做默认运算（zero），所有运算类指令全废。
  // ② alu.io.op1 的 Mux：来源信号=InstructionAddress 时选 PC，否则选 rs1。
  //    选 PC 的是 auipc/jal/B 型（算 PC+立即数），其余选 rs1；lui 也走 rs1
  //    这一路，但译码把 lui 的 rs1 读地址强制成 x0，读出的就是 0。
  // ③ alu.io.op2 的 Mux：来源信号=Immediate 时选立即数，否则选 rs2；
  //    只有 R 型选 rs2（两个寄存器运算），其余指令的第二操作数都是立即数。
  // Mux(条件, 真值, 假值) 是 Chisel 的二选一选择器，条件是 1 位 Bool；
  // 这里用 === 把来源信号与编码常量比较，得到选择条件。
  // 【问答】问：jal 的 ALU 结果是什么、最后写回什么？
  // 答：ALU 算 PC+立即数（跳转目标），但写回选的是 PC+4 返回地址，
  // 两者不同，不要混淆；目标地址另由下面的 if_jump_address 给出。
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
  // lab1(Execute) end


  // 结果直接透传：本模块不再加工，用不用、怎么用由访存和写回决定。
  // ALU 结果兼作访存地址（load/store）与写回候选值
  io.mem_alu_result := alu.io.result

  // 跳转标志是三项或：jal、jalr 无条件为真；B 型还要看比较结果。
  // 表达式里 && 比 || 结合更紧，所以第三项是“是 B 型 且 比较成立”，
  // 前两项不会被后面的条件误伤；写代码时靠括号把 jalr 项单独括起。
  // MuxLookup 按 funct3 查比较方式：beq/bne 看相等，blt/bge 有符号比较
  // （转 SInt），bltu/bgeu 无符号比较（UInt 本义），默认 false 不跳。
  // 比较对象是 rs1/rs2 原值而不是 ALU 操作数：B 型的 op1 已被换成 PC，
  // 若拿 ALU 输入比较就会拿 PC 和立即数比，完全错误——这是易错点。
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
  // 目标地址单独用一个加法器算，不复用 ALU 结果：虽然数值上与 ALU 的
  // PC+立即数/rs1+立即数相同，但独立表达式不依赖操作数来源信号，
  // 来源信号改动时跳转目标不受牵连，语义更直白（代价是多一个加法器）。
  // 注意本实现未按规范把 jalr 目标最低位清零，靠程序保证目标对齐。
  // 不跳时这个地址算出来也无妨，取指模块只在 jump_flag 为真时采用它。
  // 跳转目标：jalr 用 rs1+立即数，其余（jal/B 型）用 PC+立即数
  io.if_jump_address := io.immediate + Mux(opcode === Instructions.jalr, io.reg1_data, io.instruction_address)
}
