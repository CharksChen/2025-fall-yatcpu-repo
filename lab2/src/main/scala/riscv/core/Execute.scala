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
执行模块：ALU 算普通指令结果并判定跳转；Lab2 新增 CSR 新值计算。
两条数据流别混：CSR 旧值经 WB 写回 rd，本模块输出的 CSR 新值写回 CSR 寄存器组。
跳转结果同时送 IF（改 PC）和 CLINT（定中断返回地址）。
接口：入指令字、当前 PC、rs1/rs2 读数、立即数、操作数来源控制、CSR 旧值；
出 ALU 结果（去 MEM/WB）、CSR 新值（去 CSR 寄存器组）、跳转标志与目标（去 IF/CLINT）。
邻居：ID 给控制与立即数，寄存器堆给操作数，CSR 给旧值；
本模块内部再分工：ALUControl 译运算、ALU 计算、本文件选操作数判跳转算 CSR 新值。
纯组合逻辑、无状态：所有输出当拍算完，状态更新发生在 PC/寄存器堆/CSR。
验收问：EX 为什么同时输出 ALU 结果和 CSR 新值两路？
答：CSR 指令的 ALU 结果没人用（rd 写的是旧值），但通路不分叉更简单，
两路并行算、由 ID 的写使能和 WB 的来源选择决定谁真正生效。
*/
package riscv.core

import chisel3._
import chisel3.util.{Cat, MuxLookup}
import riscv.Parameters

// 本文件三块逻辑：操作数选择与 ALU 计算、分支/跳转判定、CSR 新值计算；
// 第三块是 lab2 学生填写部分，前两块沿用 Lab1。
class Execute extends Module {
  val io = IO(new Bundle {
    // instruction_address 是当前 PC：分支/jal 目标与 auipc 都以它为基址；
    // reg1_data/reg2_data 是 rs1/rs2 的组合读数，immediate 已由 ID
    // 按指令格式拼好并符号扩展，这里直接用、不再处理格式。
    val instruction = Input(UInt(Parameters.InstructionWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val reg1_data = Input(UInt(Parameters.DataWidth))
    val reg2_data = Input(UInt(Parameters.DataWidth))
    val immediate = Input(UInt(Parameters.DataWidth))
    // aluop1/2_source 是 ID 给的一位选择信号：op1 在 PC 与 rs1 间选，
    // op2 在 rs2 与立即数间选，编码定义在 InstructionDecode.scala。
    val aluop1_source = Input(UInt(1.W))
    val aluop2_source = Input(UInt(1.W))
    // csr_reg_read_data 是 CSR 旧值：csrrs/csrrc 要在旧值上置位/清位，
    // 所以必须把旧值送进 EX；同一旧值还经 WB 写回 rd，两路并行。
    // 输入旧CSR值：CSRRS/CSRRC需要与源操作数做位运算。
    val csr_reg_read_data = Input(UInt(Parameters.DataWidth))

    // mem_alu_result 名义上去 MEM，实际同时去 WB（算术结果）和 MEM
    // （访存地址），是同一根线扇出到两处；if_jump 两信号去 IF 改 PC，
    // 同时被 CLINT 读取定中断返回地址。
    val mem_alu_result = Output(UInt(Parameters.DataWidth))
    // 输出准备写回CSR的新值，不是写回普通寄存器rd的旧值。
    val csr_reg_write_data = Output(UInt(Parameters.DataWidth))
    val if_jump_flag = Output(Bool())
    val if_jump_address = Output(UInt(Parameters.DataWidth))
  })

  // 字段切分与 ID 重复一份：EX 只需要 opcode/funct3/funct7 做译码与
  // CSR 运算选择，自己切比从 ID 多拉几根线更简单，字段位置是规范固定的。
  // 从32位指令取[6:0] opcode、[14:12] funct3；CSR指令属于SYSTEM(opcode=0x73)。
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)

  // 实例化 ALU 与 ALUControl 两个子模块：控制译码与数据运算分离，
  // 本文件只负责把字段、操作数和结果接起来。
  val alu = Module(new ALU)
  val alu_ctrl = Module(new ALUControl)

  // 译码通路：字段进 ALUControl，译出的 func 直接喂 ALU；
  // 操作数通路与之并行，两条链在 ALU 处汇合，单周期内算完。
  alu_ctrl.io.opcode := opcode
  alu_ctrl.io.funct3 := funct3
  alu_ctrl.io.funct7 := funct7
  alu.io.func := alu_ctrl.io.alu_funct
  // op1 选择：auipc/分支/jal 选 PC（算 PC+偏移），其余选 rs1；
  // lui 时 ID 已强制 rs1 读 x0，所以选 rs1 也得到 0+立即数。
  alu.io.op1 := Mux(
    io.aluop1_source === ALUOp1Source.InstructionAddress,
    io.instruction_address,
    io.reg1_data,
  )
  // op2 选择：只有 R 型选 rs2，其余选立即数——load/store 的偏移、
  // I 型运算的常数、分支/jal 的偏移都走立即数这一路。
  alu.io.op2 := Mux(
    io.aluop2_source === ALUOp2Source.Immediate,
    io.immediate,
    io.reg2_data,
  )
  // 跳转判定三部分或起来：jal/jalr 无条件跳，B 型看比较结果；
  // 比较直接用 rs1/rs2 原始读数，不借 ALU 的 slt 结果，省一层依赖。
  // 六种分支：beq/bne 比相等，blt/bge 有符号比，bltu/bgeu 无符号比，
  // funct3 编码与 InstructionsTypeB 表一一对应，未列出的 funct3 不跳。
  // 该跳转判断结果会被CLINT读取，以确定硬件中断的恢复地址。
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
  // 跳转目标：jalr 用 rs1+立即数（函数返回/间接调用），其余用 PC+立即数；
  // 注意本实现没做规范要求的目标最低位清零，教学简化、答题按代码说。
  // 目标每拍都算好摆着，跳不跳由 if_jump_flag 决定，IF 只做选择。
  io.if_jump_address := io.immediate + Mux(opcode === Instructions.jalr, io.reg1_data, io.instruction_address)
  // ALU 结果直通输出：算术指令它是结果，访存指令它是地址，
  // 分支/jal 它是目标（与 if_jump_address 重复算了一份，通路简单优先）。
  // 普通算术结果照旧送往MEM/WB，不要用CSR新值覆盖它。
  io.mem_alu_result := alu.io.result
  // 实验留白：CSRRW(I)新值=源操作数；CSRRS(I)=旧值|源；CSRRC(I)=旧值&~源。funct3高位区分寄存器版与立即数版；zimm取instruction[19:15]零扩展。
  //lab2(CLINTCSR)
  
  //io.csr_reg_write_data :=

  // lab2(CLINTCSR)

  // 【重点】CSR 新值计算是 lab2 学生填写部分，核心是读-改-写三选一：
  // 先选源操作数（寄存器 rs1 或 5 位立即数 zimm），再按 funct3 决定
  // 直接覆盖、按位或置位、按位与清位，最后只对 CSR 指令输出。
  // 旧值写回 rd、新值写回 CSR，两件事同拍完成、互不干扰，
  // 这就是 CSR 指令的原子读-改-写语义。
  // 【重点】CSR 新值计算。funct3 最高位区分立即数版/寄存器版：立即数版源操作数是
  // instruction[19:15] 的 zimm 零扩展（不是符号扩展的 immediate），寄存器版取 rs1。
  // csrrw(i) 新值=源；csrrs(i) 旧值|源（置位）；csrrc(i) 旧值&~源（清位）。
  // rd 得到旧值（经 WB），这里输出新值写回 CSR，合起来是原子读-改-写。
  // 源操作数选择看 funct3 最高位：1 是立即数版（csrrwi/csrrsi/csrrci），
  // 源是 zimm——指令 [19:15] 字段零扩展到 32 位（Cat 前面补 27 个 0），
  // 不是 ID 拼的符号扩展立即数，zimm 只有 5 位、取值 0~31；
  // 0 是寄存器版，源是 rs1 的读数。zimm 与 rs1 共用同一字段位置，
  // 靠 funct3 区分解释方式，这是 RISC-V 字段复用的典型例子。
  val csr_operand = Mux(
    funct3(2),
    Cat(0.U(27.W), io.instruction(19, 15)),
    io.reg1_data
  )

  // 新值三选一（每种含寄存器版与立即数版，算法相同只差源操作数）：
  // csrrw(i) 直接覆盖，新值=源，适合整体写 mtvec/mepc 等；
  // csrrs(i) 旧值或源，源中为 1 的位被置 1、其余位保持，适合开 MIE；
  // csrrc(i) 旧值与源的取反，源中为 1 的位被清 0、其余保持，适合关 MIE。
  // MuxLookup 默认值取旧值：funct3 不是六种之一时新值=旧值，写回去无变化。
  // 老师可能问：csrrs 和 csrrc 为什么不直接用 csrrw 代替？
  // 答：置位/清位不需要先读出再算再写回，一条指令原子完成，
  // 且不会误改其他位；开/关 MIE 时 mstatus 其余位必须原样保留。
  val csr_new_value = MuxLookup(
    funct3,
    io.csr_reg_read_data,
    IndexedSeq(
      InstructionsTypeCSR.csrrw  -> csr_operand,
      InstructionsTypeCSR.csrrwi -> csr_operand,

      InstructionsTypeCSR.csrrs  ->
        (io.csr_reg_read_data | csr_operand),
      InstructionsTypeCSR.csrrsi ->
        (io.csr_reg_read_data | csr_operand),

      InstructionsTypeCSR.csrrc  ->
        (io.csr_reg_read_data & (~csr_operand)),
      InstructionsTypeCSR.csrrci ->
        (io.csr_reg_read_data & (~csr_operand))
    )
  )

  // 输出门控：非 CSR 指令输出 0 而非算好的新值，避免误写；
  // 但真正决定写不写的是 ID 的 csr_reg_write_enable 双重保险，
  // 这里清零只是让波形/调试时一眼看出本拍没有 CSR 写数据。
  // ecall/mret 的 opcode 也是 0x73，但 funct3=0 不在六种之列，
  // 新值走默认旧值且 ID 不开写使能，所以不会误写 CSR。
  // 非 CSR 指令输出 0；是否真写 CSR 由 ID 的写使能决定。
  io.csr_reg_write_data := Mux(
    opcode === Instructions.csr,
    csr_new_value,
    0.U(Parameters.DataWidth)
  )

  
}
