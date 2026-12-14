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
// 译码是整机控制中心：一条指令进来，全部控制信号同周期组合生成，
// 没有状态机、没有时钟参与；后续模块只按信号行事，不再回头看指令
// （Execute/访存例外，它们还要 funct 字段做细分，见各自文件）。
// 文件结构：前半是编码常量表（opcode/funct3/控制信号编码），
// 后半是 InstructionDecode 模块本体（切字段、拼立即数、生成控制信号）。
// 常量集中定义的好处：各模块引用名字而非裸二进制，改编码只改一处，
// 验收对照指令集手册时也能逐项核对。
// 【问答】问：译码为什么不需要时钟？答：它只是字段切片加查表选择，
// 输入指令一到输出就定，单周期数据通路要求它同周期给出全部控制信号。
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// opcode 大类编码（指令[6:0]）：只列本设计用到的五类，其余在 Instructions 里。
// 注意 RM 的 M 指“寄存器-寄存器”大类（含 M 扩展共用同一 opcode），
// 不是说已实现乘除法；M 扩展靠 funct7=0000001 区分，本设计未区分。
object InstructionTypes {
  val L = "b0000011".U
  val I = "b0010011".U
  val S = "b0100011".U
  val RM = "b0110011".U
  val B = "b1100011".U
} // L=load，I=立即数运算，S=store，RM=R 型寄存器运算，B=分支

// 单独成类的 opcode：lui/auipc 是 U 型，jal 是 J 型，jalr 是 I 型变体，
// csr/fence 在 lab1 不执行（译码不给写使能，相当于 NOP），为 lab2 预留。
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
// load 的 funct3 编码：低两位定宽度（字节/半字/字），最高位定扩展方式，
// funct3[2]=0 符号扩展（lb/lh）、=1 零扩展（lbu/lhu），访存模块据此处理。
object InstructionsTypeL { // load 的 funct3：区分读多宽、如何扩展
  val lb = "b000".U
  val lh = "b001".U
  val lw = "b010".U
  val lbu = "b100".U
  val lhu = "b101".U
}

// I 型运算的 funct3 编码 0~7 与 ALU 功能一一对应（见 ALUControl 的查表）；
// sri=5 同时代表 srli/srai，再靠 funct7[5] 区分逻辑/算术右移。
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

// store 的 funct3：sb/sh/sw 只有三种宽度，没有扩展问题（写出去不扩展）。
object InstructionsTypeS {
  val sb = "b000".U
  val sh = "b001".U
  val sw = "b010".U
}

// R 型运算 funct3 与 I 型同规律：0=add/sub、5=srl/sra，都要看 funct7[5]。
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

// M 扩展 funct3 编码表仅作预留：本设计 ALU 无乘除硬件，这些指令若出现
// 会被当普通 R 型译码（结果错误），程序里不能使用乘除指令。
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

// 分支 funct3 编码：注意 010/011 未定义（规范保留），Execute 查表默认不跳；
// blt/bge 有符号、bltu/bgeu 无符号，编码上只差 funct3 最高位一类规律。
object InstructionsTypeB {
  val beq = "b000".U
  val bne = "b001".U
  val blt = "b100".U
  val bge = "b101".U
  val bltu = "b110".U
  val bgeu = "b111".U
}

// CSR 指令 funct3 编码，lab2 用：低两位定操作（写/置位/清零），
// 最高位定操作数来源（寄存器/立即数 uimm）。lab1 仅定义、未使用。
object InstructionsTypeCSR {
  val csrrw = "b001".U
  val csrrs = "b010".U
  val csrrc = "b011".U
  val csrrwi = "b101".U
  val csrrsi = "b110".U
  val csrrci = "b111".U
}

// 完整 32 位指令字常量：NOP=addi x0,x0,0，取指在指令无效时注入它；
// mret/ret/ecall/ebreak 是 lab2 异常与返回用的整字编码，需整字比较识别。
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

// 控制信号编码区：来源选择信号都用具名常量，避免各模块对 0/1 含义理解不一。
// op1 来源 1 位：0=寄存器 rs1，1=PC。译码产生、Execute 的 Mux 消费。
object ALUOp1Source {
  val Register = 0.U(1.W)
  val InstructionAddress = 1.U(1.W)
} // op1 来源编码：0=寄存器，1=PC

// op2 来源 1 位：0=寄存器 rs2，1=立即数。只有 R 型选寄存器。
object ALUOp2Source {
  val Register = 0.U(1.W)
  val Immediate = 1.U(1.W)
} // op2 来源编码：0=寄存器，1=立即数

// 写回来源 2 位：候选有三路所以要 2 位；编码 2 预留给 CSR（lab2 启用），
// lab1 只产生 0/1/3，WriteBack 对未列出的编码默认选 ALU 结果。
object RegWriteSource {
  val ALUResult = 0.U(2.W)
  val Memory = 1.U(2.W)
  //val CSR = 2.U(2.W)
  val NextInstructionAddress = 3.U(2.W)
} // 写回来源编码：0=ALU 结果，1=内存数据，3=PC+4（2 预留给 CSR，未启用）

// 模块本体。端口按去向命名：regs_ 去寄存器堆，ex_ 去 Execute，
// memory_ 去访存，wb_ 去写回，reg_write_ 去寄存器堆写口。
class InstructionDecode extends Module {
  val io = IO(new Bundle {
    // 唯一输入：取指送来的 32 位指令字（无效时是 NOP，译码照常工作）。
    // 输出分四组：两个读地址、立即数与操作数来源、访存使能、写回控制。
    // 读地址 5 位（32 个寄存器），立即数已符号扩展到 32 位再送出，
    // Execute 拿到即可直接当操作数，不必再处理扩展问题。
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
  // RISC-V 字段位置固定：所有格式的 rs1/rs2/rd 都在同一位置，
  // 好处是还没译出指令类型就能先把读地址送给寄存器堆，缩短关键路径。
  // 本模块实际只用 opcode/rs1/rs2；funct3/funct7/rd 切出未用（rd 在下面
  // 直接用 instruction(11,7) 输出），保留切片是为了对照字段表、方便扩展。
  // 指令字段切片：opcode[6:0]、rd[11:7]、funct3[14:12]、rs1[19:15]、rs2[24:20]、funct7[31:25]
  val opcode = io.instruction(6, 0)
  val funct3 = io.instruction(14, 12)
  val funct7 = io.instruction(31, 25)
  val rd = io.instruction(11, 7)
  val rs1 = io.instruction(19, 15)
  val rs2 = io.instruction(24, 20)


  // lui 的语义是把立即数装进 rd，不需要寄存器操作数；但数据通路里
  // ALU 的 op1 只能选 PC 或 rs1，于是把读地址改成 x0、读出恒定的 0，
  // ALU 算 0+立即数即得结果——用现有通路凑出 lui，不必加专用旁路。
  // 【问答】问：为什么不给 lui 在 Execute 加一路 0 输入？
  // 答：改读地址只需译码一个 Mux，复用 x0 恒 0 的特性，硬件更省。
  // lui 不读寄存器：rs1 读地址强制为 x0，使 ALU 算 0+立即数
  io.regs_reg1_read_address := Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1)

  // rs2 读地址无条件直送：不需要 rs2 的指令读出什么都无妨，不会被采用。
  io.regs_reg2_read_address := rs2
  // 立即数拼接是译码最易错处，逐格式讲清位数账（总宽必须凑满 32）：
  // I/L/jalr 型：立即数是指令[31:20] 共 12 位，符号位是[31]；
  //   代码写 Fill(21,符号)+[30:20] 共 21+11=32，符号位本身被 Fill 复制，
  //   所以低段只取[30:20] 不重复取[31]，效果等同 12 位符号扩展。
  // S 型：立即数被拆成[31:25]和[11:7]两段（rs2 占了中间），拼接时合拢。
  // B 型：偏移位序被打散在[31]、[7]、[30:25]、[11:8]，最低位补 0，
  //   因为分支偏移是 2 的倍数，编码时省掉恒 0 的最低位换取更大范围。
  // U 型（lui/auipc）：立即数就是高 20 位[31:12]，低 12 位补 0，不扩展。
  // J 型（jal）：偏移打散在[31]、[19:12]、[20]、[30:21]，最低位补 0，
  //   Fill(12)+8+1+10+1=32。位序打散是为复用各格式的字段位置、省硬件。
  // MuxLookup 以 opcode 查表选拼接方式，未命中默认 I 型格式（12 位扩展），
  // R 型等无立即数指令落到默认也无妨，因为 op2 来源不会选立即数。
  // Fill(n,x) 是把 1 位 x 复制 n 份，Cat 是按参数顺序高位到低位拼接。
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



  // 拼好的立即数送 Execute；同时它也是跳转目标计算的偏移量来源。
  io.ex_immediate := immediate
  // op1 来源只看 opcode：三类要算 PC 相对地址的指令选 PC，
  // 其余（运算/load/store/jalr/lui）选 rs1 读出值（lui 时为 0）。
  // op1 选 PC 的只有 auipc/B/jal（算 PC+立即数），其余选 rs1
  io.ex_aluop1_source := Mux(
    opcode === Instructions.auipc || opcode === InstructionTypes.B || opcode === Instructions.jal,
    ALUOp1Source.InstructionAddress,
    ALUOp1Source.Register
  )




  // lab1(InstructionDecode)
  // 以下 4 个信号是 lab1 要求补全的译码输出：ex_aluop2_source、
  // memory_read_enable、memory_write_enable、wb_reg_write_source。


/*究竟要补什么，从前面来看，很明显补充对ALU第二个操作数来源
| 指令 | ALU 计算 | 第二个输入 |
| `add x3, x1, x2` | `x1 + x2` | 寄存器 |
| `sub x3, x1, x2` | `x1 - x2` | 寄存器 |
| `addi x3, x1, 5` | `x1 + 5` | 立即数 |
| `lw x3, 8(x1)` | 地址为 `x1 + 8` | 立即数 |
| `sw x3, 8(x1)` | 地址为 `x1 + 8` | 立即数 |
| `beq x1, x2, offset` | 目标地址为 `PC + offset` | 立即数 |
| `jal` | 目标地址为 `PC + offset` | 立即数 |  
*/

  // 操作数 2 的来源只由指令“格式”决定，与具体做哪种运算无关：
  // R 型（opcode 0110011）两个操作数都在寄存器里；其余格式（I / L / S / B / J）
  // 的第二个操作数一定是立即数，所以只用 opcode 判断一次就够了，不用看 funct3。
  // 【重点】补全的四个控制信号逐个讲清判据与理由：
  // ① ex_aluop2_source：只有 R 型（RM）的第二操作数是寄存器 rs2，
  //    其余指令（I 型运算、load/store 地址、跳转目标、lui/auipc）
  //    第二操作数都是立即数，所以判据是 opcode==RM 选 Register、否则 Immediate。
  // ② memory_read_enable：只有 load（L 型）读内存，判据 opcode==L。
  // ③ memory_write_enable：只有 store（S 型）写内存，判据 opcode==S；
  //    一条指令不可能既是 L 又是 S，两使能天然互斥，访存不用仲裁。
  // ④ wb_reg_write_source：load 写回内存数据，jal/jalr 写回返回地址
  //    PC+4，其余写回 ALU 结果；嵌套 Mux 先判 load、再判跳转、默认 ALU。
  // 四个信号都只依赖 opcode、不看 funct3：因为大类已决定数据通路走向，
  // funct3 只影响类内细节（运算种类、访存宽度），由 ALUControl/访存处理。
  // 【问答】问：store 指令的 wb_reg_write_source 是什么、要紧吗？
  // 答：落到默认 ALUResult，但 reg_write_enable 为假、根本不写寄存器，
  // 所以选什么都无妨——控制信号要结合写使能一起看才有意义。
  // 【重点】lab1 补全以下 4 个控制信号，全部只看 opcode：op2 来源
  // （R 型选 rs2，其余选立即数）、访存使能（L 型读、S 型写，不会同时为真）、
  // 写回来源（load 选内存数据，jal/jalr 选 PC+4 返回地址，其余选 ALU 结果）。



  io.ex_aluop2_source := Mux(
    opcode === InstructionTypes.RM, 
    ALUOp2Source.Register,
    ALUOp2Source.Immediate
  )
  // 使能信号就是 opcode 比较的 Bool 结果，直接赋值，不需要 Mux。
  io.memory_read_enable := (opcode === InstructionTypes.L)
  io.memory_write_enable := (opcode === InstructionTypes.S)


  // 写回来源嵌套 Mux 的优先级：load 优先于跳转，两者 opcode 不同不会冲突，
  // 嵌套顺序只为表达三选一；编码含义见文件前半的 RegWriteSource。
  io.wb_reg_write_source := Mux(
    opcode === InstructionTypes.L,
    RegWriteSource.Memory,
    Mux(
      opcode === Instructions.jal || opcode === Instructions.jalr,
      RegWriteSource.NextInstructionAddress,
      RegWriteSource.ALUResult
    )
  )
  // lab1(InstructionDecode) end






  // 写使能白名单：R/I/L 型、auipc、lui、jal、jalr 共七类产生 rd 结果；
  // S 型把数据写内存、B 型只改 PC、fence/CSR（lab1）无结果，都不写。
  // 用白名单而非黑名单：未识别 opcode 默认不写，误译码也不会污染寄存器。
  // 写寄存器使能：只有产生结果的指令才写（S/B 型不写）
  io.reg_write_enable := (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) ||
    (opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) ||
    (opcode === Instructions.jal) || (opcode === Instructions.jalr)

  // 写地址恒为 rd 字段[11:7]，无条件输出；写不写由上面的使能把关，
  // 写 x0 也无妨，寄存器堆内部会忽略对 x0 的写入（双保险）。
  io.reg_write_address := io.instruction(11, 7)





}
