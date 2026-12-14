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
接口：入 32 位指令字，出全部控制信号——寄存器读地址、立即数、操作数来源、
访存使能、写回来源、通用寄存器写使能/地址、CSR 写使能/地址。
邻居：指令来自 IF；控制信号分发给寄存器堆、EX、MEM、WB、CSR 五处，
它是单周期 CPU 的“指挥”：数据通路只有一套，每拍靠这些信号配置成当前指令。
纯组合译码、无状态；前半文件是编码常量表，后半是译码模块本体。
验收问：ID 和 ALUControl 都在译码，分工是什么？
答：ID 按 opcode 出全局控制（操作数来源、写回、访存），
ALUControl 只把 opcode/funct3/funct7 细译成 ALU 的运算种类。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// 编码常量表：把规范的二进制编码起名字，译码时用名字比较而非裸数字，
// 可读且不易写错；这些 object 都是编译期常量，不产生硬件。
// opcode 低 7 位先分大类：L=load，I=立即数运算，S=store，
// RM=寄存器运算（R 型与 M 乘除扩展共用），B=分支。
// 各指令大类的 opcode；RM 表示 R 型与 M 扩展共用同一 opcode，靠 funct7 区分。
object InstructionTypes {
  val L = "b0000011".U
  val I = "b0010011".U
  val S = "b0100011".U
  val RM = "b0110011".U
  val B = "b1100011".U
}

// 单独成类的 opcode：lui/auipc 装立即数，jal/jalr 跳转并写返回地址，
// csr 是 SYSTEM 类（0x73，含 CSR 指令与 ecall/ebreak/mret），
// fence 是访存屏障（本单周期实现无需动作，译码默认不写不访存即等效 NOP）。
object Instructions {
  val lui = "b0110111".U
  val nop = "b0000001".U
  val jal = "b1101111".U
  val jalr = "b1100111".U
  val auipc = "b0010111".U
  val csr = "b1110011".U
  val fence = "b0001111".U
}

// load 的 funct3 编码：lb/lh/lw 有符号扩展，lbu/lhu 零扩展，
// funct3[2] 正好区分有无符号，MEM 级据此选扩展方式。
object InstructionsTypeL {
  val lb = "b000".U
  val lh = "b001".U
  val lw = "b010".U
  val lbu = "b100".U
  val lhu = "b101".U
}

// I 型运算的 funct3 编码：与 R 型同号对应（addi 对 add、andi 对 and），
// sri 是 srli/srai 的统称，再靠 funct7[5] 分逻辑/算术右移。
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

// store 的 funct3 编码：sb/sh/sw 决定写 1/2/4 字节，
// MEM 级据此生成 write_strobe 字节掩码。
object InstructionsTypeS {
  val sb = "b000".U
  val sh = "b001".U
  val sw = "b010".U
}

// R 型运算的 funct3 编码：add_sub 与 sr 各含两种运算靠 funct7[5] 分，
// 其余 funct3 一一对应一种运算，ALUControl 查的就是这张表。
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

// M 扩展乘除法的 funct3 编码表：本 lab 未实现乘除法单元，
// 这张表只是预留定义，ALUControl 不查它，mul 等指令不会被正确执行。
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

// 分支的 funct3 编码：beq/bne 比相等，blt/bge 有符号，bltu/bgeu 无符号；
// 编码跳过了 010/011，EX 的比较表与此一一对应。
object InstructionsTypeB {
  val beq = "b000".U
  val bne = "b001".U
  val blt = "b100".U
  val bge = "b101".U
  val bltu = "b110".U
  val bgeu = "b111".U
}

// CSR 指令 funct3 编码规律：低两位 01/10/11 分别是写/置位/清位，
// 最高位分寄存器版（0）与立即数版（1）；funct3=000 是 ecall/ebreak/mret
// 等环境指令，不走 CSR 读写通路，由 CLINT 整字匹配处理。
// 六种CSR运算：001/010/011使用rs1，101/110/111使用5位立即数zimm。
object InstructionsTypeCSR {
  val csrrw = "b001".U
  val csrrs = "b010".U
  val csrrc = "b011".U
  val csrrwi = "b101".U
  val csrrsi = "b110".U
  val csrrci = "b111".U
}

// NOP 的完整编码 addi x0,x0,0：写 x0 被丢弃、结果不用，等于什么都不做；
// 取指无效时喂它作安全空转，汇编里的 nop 伪指令展开的也是它。
object InstructionsNop {
  val nop = 0x00000013L.U(Parameters.DataWidth)
}

// mret 整字编码 0x30200073：CLINT 靠全字相等识别，不看字段拆分；
// ret 是 jalr x0,0(ra) 的伪指令编码，函数返回用，硬件按普通 jalr 执行。
object InstructionsRet {
  val mret = 0x30200073L.U(Parameters.DataWidth)
  val ret = 0x00008067L.U(Parameters.DataWidth)
}

// ecall/ebreak 整字编码：与 mret 同属 SYSTEM 类、funct3 都为 0，
// 靠 [31:20] 字段区分，CLINT 整字匹配后按不同 mcause 陷入。
object InstructionsEnv {
  val ecall = 0x00000073L.U(Parameters.DataWidth)
  val ebreak = 0x00100073L.U(Parameters.DataWidth)
}

// 操作数来源编码：一位信号，0 选寄存器、1 选 PC 或立即数；
// ID 产生、EX 消费，编码定义放这里保证两边理解一致。
object ALUOp1Source {
  val Register = 0.U(1.W)
  val InstructionAddress = 1.U(1.W)
}

object ALUOp2Source {
  val Register = 0.U(1.W)
  val Immediate = 1.U(1.W)
}

// 写回来源编码：两位选四路（ALU 结果/访存读数/CSR 旧值/PC+4），
// ID 按 opcode 产生、WB 按编码选数据，Lab2 新增 CSR 这一路。
// CSR新增写回数据源，选择CSR旧值供普通寄存器rd写入。
object RegWriteSource {
  val ALUResult = 0.U(2.W)
  val Memory = 1.U(2.W)
  val CSR = 2.U(2.W)
  val NextInstructionAddress = 3.U(2.W)
}

// 译码模块本体：切字段、拼立即数、产生控制信号，全部组合逻辑；
// 输出信号按去向分组命名：ex_ 给 EX，memory_ 给 MEM，wb_ 给 WB，
// reg_/regs_ 给寄存器堆，csr_ 给 CSR 寄存器组。
class InstructionDecode extends Module {
  val io = IO(new Bundle {
    // 唯一输入是指令字；所有输出都是它的组合函数，
    // 指令一变控制信号立刻变，单周期内与数据通路同步传播。
    val instruction = Input(UInt(Parameters.InstructionWidth))

    // 输出分四组：寄存器读地址（rs1/rs2 字段）、EX 的立即数与来源选择、
    // MEM 的访存使能、WB 的写回来源与寄存器写控制，外加 CSR 写控制。
    // csr_reg_address 虽声明 32 位，实际只装 [31:20] 的 12 位编号。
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
  // 字段位置全格式统一是 RISC-V 的设计特点：rs1/rs2/rd 永远在同一位置，
  // 译码不必先判格式就能读寄存器；CSR 编号复用 [31:20]（原立即数字段），
  // zimm 复用 rs1 字段 [19:15]，靠 opcode/funct3 决定怎么解释。
  // RISC-V 固定字段位置：opcode[6:0]、rd[11:7]、funct3[14:12]、rs1/zimm[19:15]、
  // rs2[24:20]、funct7[31:25]；CSR 地址复用 [31:20]。
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val rs1 = io.instruction(19, 15)
  val rs2 = io.instruction(24, 20)

  // rs1 读地址特例：lui 强制读 x0，让 EX 的 ALU 算 0+立即数得到高位立即数，
  // 省掉一条专用通路；其余指令直接用 rs1 字段，包括 CSR 立即数指令
  // （读出的数据 EX 不用，它自己从指令取 zimm，多读一次无副作用）。
  // lui 的 rs1 读地址强制为 x0，使 ALU 算 0+立即数；CSR 立即数指令仍给出 rs1 地址，
  // 但 Execute 用指令里的 zimm，而不是该读口的数据。
  io.regs_reg1_read_address := Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1)
  io.regs_reg2_read_address := rs2
  // 立即数拼装是译码最易错处：各格式把立即数拆散在指令不同位置
  // （为的是让符号位永远在 bit31、字段位置尽量统一），这里按格式重组。
  // 符号扩展用 Fill 复制符号位填满高位；B/J 型最低位补 0 因为偏移
  // 按 2 字节对齐、最低位恒为 0，编码时省掉这一位换取更大偏移范围。
  // U 型不扩展：立即数本就是高 20 位，低 12 位补 0 直接成型。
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
  // 拼好的 32 位立即数送 EX：作运算操作数、访存偏移或跳转偏移，
  // 用途由 opcode 决定，ID 只负责把数值还原正确。
  io.ex_immediate := immediate
  // 来源选择与 ALUControl 的运算选择配套：auipc/分支/jal 的 op1 取 PC
  // 算 PC 相对地址，其余取 rs1；op2 只有 R 型取 rs2，其余取立即数。
  // 例：load 是 op1=rs1、op2=偏移、运算=add，三信号合起来即地址计算。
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
  // 访存使能只看 opcode 大类：L 类读、S 类写，其余指令都不访存；
  // 具体读/写多宽由 MEM 看 funct3 决定，ID 不细分。
  io.memory_read_enable := opcode === InstructionTypes.L
  io.memory_write_enable := opcode === InstructionTypes.S
  // 写回来源按 opcode 查表：load 选访存读数，jal/jalr 选 PC+4 返回地址，
  // CSR 指令选 CSR 旧值，其余默认 ALU 结果；与 reg_write_enable 配合，
  // 不写 rd 的指令选哪路都无所谓，因为写使能关着。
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
  // 写使能白名单：只有带 rd 且产生结果的指令才写通用寄存器，
  // S/B 型不写（它们的 [11:7] 是立即数字段而非 rd）；
  // CSR 类含 ecall/mret，其 rd 字段为 0，写 x0 被寄存器堆丢弃、无害。
  // 只有带 rd 的指令才写通用寄存器，S/B 型不写。CSR opcode 含 ecall/mret，
  // 其 rd 字段为 0，写 x0 会被寄存器堆丢弃。
  io.reg_write_enable := (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) ||
    (opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) ||
    (opcode === Instructions.jal) || (opcode === Instructions.jalr) || (opcode === Instructions.csr)
  // 写地址就是 rd 字段直通；CSR 地址取 [31:20] 直通，
  // 两者都是字段直连、无逻辑，译码的活主要在上面的控制信号。
  io.reg_write_address := io.instruction(11, 7)
  // 再强调：CSR 编号与内存地址是两套空间，0x300 号 CSR 不是内存 0x300，
  // 访问 CSR 用 csrrw 等专用指令，访问 Timer 用 load/store 访问 MMIO 地址。
  // CSR独立编址为12位，与MMIO内存地址完全不同。
  io.csr_reg_address := io.instruction(31,20)
  // CSR 写使能：opcode 是 SYSTEM 且 funct3 为六种 CSR 运算之一才写；
  // ecall/ebreak/mret 的 funct3=0 被排除，不会误写 CSR。
  // 教学简化：规范规定 csrrs/csrrc 且 rs1=x0（或 zimm=0）时不写，
  // 本实现照写新值（置位/清位零掩码等于写回原值，结果无差别）。
  // 教学实现仅按6种funct3允许CSR写入；尚未完整区分rs1=x0/zimm=0的无写副作用规则。
  io.csr_reg_write_enable := (opcode === Instructions.csr) && (
    funct3 === InstructionsTypeCSR.csrrw || funct3 === InstructionsTypeCSR.csrrwi ||
      funct3 === InstructionsTypeCSR.csrrs || funct3 === InstructionsTypeCSR.csrrsi ||
      funct3 === InstructionsTypeCSR.csrrc || funct3 === InstructionsTypeCSR.csrrci
    )
}
