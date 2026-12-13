// Copyright 2021 Howard Lau
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
InstructionDecode.scala —— 译码器（ID 阶段），Lab2 版
角色：单周期 CPU 的“翻译官”。它自己不算数据、不存状态（纯组合逻辑，没有寄存器），
输入只有一条 32 位机器指令，输出一整套控制信号，告诉后面每个模块这一拍该干什么：
读哪两个通用寄存器、立即数是多少、ALU 两个操作数各选哪一路、要不要访存、
结果写回 rd 时选哪一路数据、要不要写通用寄存器、要不要写 CSR、写哪个 CSR。
输入（大白话）：io.instruction = 取指模块 IF 送来的当前指令（32 位）。
输出（大白话）：给寄存器堆的两个读地址；给 EX 的立即数和两个操作数选择信号；
给 MEM 的读/写使能；给 WB 的写回数据来源选择；给寄存器堆的写使能和写地址(rd)；
Lab2 新增给 CSR 模块的写使能和 CSR 地址。
与邻居的连接：上游只有 IF（指令）；下游是寄存器堆、EX、MEM、WB、CSR 模块，
具体连线在 CPU.scala 里逐根接好。本模块不直接碰数据通路上的值，只发控制信号，
所以它出错的表现是“整条指令行为全错”，而不是某个数算错一点。
Lab2 相对 Lab1 新增：InstructionsTypeCSR 六种 CSR 运算的 funct3 编码、
RegWriteSource.CSR 这一路写回来源（Lab1 里被注释掉了）、
io.csr_reg_write_enable / io.csr_reg_address 两个新输出口，
以及 reg_write_enable / wb_reg_write_source 里对 SYSTEM(opcode=0x73) 的处理。
其余 opcode/funct3 常量表和立即数拼接与 Lab1 基本相同。
译码重点：从指令提取 opcode、funct3、rs1/zimm 和 CSR 地址；CSR 指令使用
opcode=0x73，读 CSR 旧值用于写回 rd，EX 负责计算要写入 CSR 的新值。
一条 CSR 指令同时做两件事：旧值 -> rd，新值 -> CSR，两条线千万别混。
可能的验收问题：
问1：CSR 指令的 opcode 和 funct3 各是多少位、怎么区分寄存器版和立即数版？
答：opcode=指令[6:0]=1110011(0x73)；funct3=指令[14:12]，最高位 funct3[2]=1 是立即数版，=0 是寄存器版。
问2：CSR 地址在指令的哪几位？和 MMIO 地址有什么区别？
答：指令[31:20] 共 12 位（如 mstatus=0x300、mtvec=0x305、mepc=0x341）；CSR 独立编址，不占内存地址空间，与 Timer 的 MMIO 地址 0x80000004 完全是两套。
问3：ecall/ebreak/mret 也走 opcode=0x73，译码器怎么不把它们当 CSR 指令写 CSR？
答：它们的 funct3=000，不在六种 CSR funct3 之内，所以 csr_reg_write_enable=0；它们靠整条指令的精确匹配在 CLINT 里被识别，译码器这边不产生 CSR 写。
问4：为什么 lui 要把 reg1 读地址强制成 0？
答：lui 不需要源寄存器，但寄存器堆读口总得给个地址；给 x0 读出 0，ALU 算 0+立即数正好得到 lui 的结果，省一路选择器。
*/
package riscv.core // 包名：本文件属于 riscv.core 包，CPU/EX/CSR 等核心模块都在这个包里，彼此可直接引用类名

import chisel3._ // 导入 Chisel 核心：Module、IO、Bundle、Input/Output、UInt/Bool、Mux、Cat、Fill、:= 等都在这里
import chisel3.util._ // 导入 Chisel 工具库：本文件主要用 MuxLookup（按 key 查表的多路选择器）
import riscv.Parameters // 导入全局参数：DataWidth=32、InstructionWidth=32、PhysicalRegisterAddrWidth=5 等位宽常量

// 下面这一大片 object 是“编码常量表”：把 RISC-V 指令编码里的魔法数起个名字，
// 后面比较 opcode/funct3 时写名字而不是裸数字。object 是 Scala 单例，相当于一组静态常量；
// "b0110011".U 是 Chisel 写法：字符串 b 开头表示二进制字面量，.U 把它变成无符号硬件常量。
object InstructionTypes { // 按 opcode 分的大类：同一大类共享一个 opcode，再靠 funct3 细分具体指令
  val L = "b0000011".U // Load 类 opcode=0000011(0x03)：lb/lh/lw/lbu/lhu，funct3 区分读几字节、符号还是零扩展
  val I = "b0010011".U // 立即数运算类 opcode=0010011(0x13)：addi/slti/xori/ori/andi/slli/srli/srai，funct3 区分运算种类
  val S = "b0100011".U // Store 类 opcode=0100011(0x23)：sb/sh/sw，funct3 区分写几字节
  val RM = "b0110011".U // 寄存器-寄存器运算类 opcode=0110011(0x33)：R 型(加减/逻辑/移位)与 M 扩展(乘除)共用，靠 funct7 区分
  val B = "b1100011".U // 条件分支类 opcode=1100011(0x63)：beq/bne/blt/bge/bltu/bgeu，funct3 区分比较方式
} // InstructionTypes 结束；注意这些都是 7 位 opcode 常量，位宽由字面量位数决定

object Instructions { // 不属于上面大类、各自独占一个 opcode 的指令（或指令组）
  val lui = "b0110111".U // lui opcode=0110111(0x37)：把 20 位立即数放到 rd 高 20 位，低 12 位清零
  val nop = "b0000001".U // 注意：这不是标准 nop 的 opcode！标准 nop=addi x0,x0,0，opcode 是 0010011；此常量全仓库无人引用，是个误导性遗留定义，验收别拿它说事
  val jal = "b1101111".U // jal opcode=1101111(0x6F)：无条件跳转并把返回地址 PC+4 写进 rd，偏移是 21 位 J 型立即数
  val jalr = "b1100111".U // jalr opcode=1100111(0x67)：跳到 rs1+立即数（最低位应清零），同样把 PC+4 写进 rd；funct3 固定 000
  val auipc = "b0010111".U // auipc opcode=0010111(0x17)：rd = PC + (20 位立即数左移 12 位)，用来拼 PC 相对地址
  val csr = "b1110011".U // SYSTEM 类 opcode=1110011(0x73)：Lab2 核心，六种 CSR 指令和 ecall/ebreak/mret 全在这个 opcode 下，靠 funct3 和高位字段再分
  val fence = "b0001111".U // fence opcode=0001111(0x0F)：内存屏障；本教学 CPU 没有实现它，译码时落到默认控制信号，实际效果近似 nop
} // Instructions 结束

object InstructionsTypeL { // Load 类内部靠 funct3[14:12] 区分的五种读法（3 位常量）
  val lb = "b000".U // lb funct3=000：读 1 字节，符号扩展到 32 位（负数高位补 1）
  val lh = "b001".U // lh funct3=001：读 2 字节（半字），符号扩展
  val lw = "b010".U // lw funct3=010：读完整 4 字节字，不需要扩展
  val lbu = "b100".U // lbu funct3=100：读 1 字节，零扩展（高位补 0）；与 lb 只差 funct3 最高位
  val lhu = "b101".U // lhu funct3=101：读 2 字节，零扩展；规律：funct3[2]=1 表示无符号(零扩展)，=0 表示有符号(符号扩展)
} // InstructionsTypeL 结束；这些常量主要在 MemoryAccess 里用，本文件只是集中定义编码表

object InstructionsTypeI { // I 类立即数运算的 funct3 编码（用十进制.U 写，与上面二进制写法等价）
  val addi = 0.U // addi funct3=000：rd = rs1 + 符号扩展立即数；nop 就是 addi x0,x0,0
  val slli = 1.U // slli funct3=001：逻辑左移，移位量在指令[24:20]，[31:25] 必须为 0
  val slti = 2.U // slti funct3=010：有符号比较 rs1 < 立即数，结果 0/1 写 rd
  val sltiu = 3.U // sltiu funct3=011：无符号比较；注意立即数先符号扩展再按无符号比
  val xori = 4.U // xori funct3=100：按位异或立即数
  val sri = 5.U // srli/srai 共用 funct3=101：再靠 funct7[30] 位区分逻辑右移(0)和算术右移(1)
  val ori = 6.U // ori funct3=110：按位或立即数
  val andi = 7.U // andi funct3=111：按位与立即数
} // InstructionsTypeI 结束；真正用这张表选 ALU 功能的是 ALUControl，本文件只定义编码

object InstructionsTypeS { // Store 类的 funct3 编码
  val sb = "b000".U // sb funct3=000：只写 rs2 的低 1 字节，靠 write_strobe 选通目标字节道
  val sh = "b001".U // sh funct3=001：写低 2 字节，选通两条字节道
  val sw = "b010".U // sw funct3=010：写完整 4 字节，四条字节道全选通
} // InstructionsTypeS 结束；store 没有 rd，指令[11:7] 位置被立即数低位占用

object InstructionsTypeR { // R 型寄存器运算的 funct3 编码（opcode=0110011 且 funct7=0000000/0100000）
  val add_sub = 0.U // add/sub 共用 funct3=000：funct7=0000000 是 add，funct7=0100000（即指令[30]=1）是 sub
  val sll = 1.U // sll funct3=001：逻辑左移，移位量取 rs2 低 5 位
  val slt = 2.U // slt funct3=010：有符号小于比较
  val sltu = 3.U // sltu funct3=011：无符号小于比较
  val xor = 4.U // xor funct3=100：按位异或
  val sr = 5.U // srl/sra 共用 funct3=101：funct7[30]=0 逻辑右移，=1 算术右移（高位补符号位）
  val or = 6.U // or funct3=110：按位或
  val and = 7.U // and funct3=111：按位与
} // InstructionsTypeR 结束

object InstructionsTypeM { // M 扩展乘除法的 funct3 编码（opcode=0110011 且 funct7=0000001，靠 funct7 与 R 型区分）
  val mul = 0.U // mul funct3=000：乘积低 32 位
  val mulh = 1.U // mulh funct3=001：有符号乘有符号，取乘积高 32 位
  val mulhsu = 2.U // mulhsu funct3=010：有符号乘无符号，取高 32 位
  val mulhum = 3.U // funct3=011 本应叫 mulhu（无符号乘无符号取高位），这里名字多写了一个 m，是命名笔误；全仓库无人引用此名，不影响功能
  val div = 4.U // div funct3=100：有符号除法，商向零截断
  val divu = 5.U // divu funct3=101：无符号除法
  val rem = 6.U // rem funct3=110：有符号取余，符号跟被除数
  val remu = 7.U // remu funct3=111：无符号取余
} // InstructionsTypeM 结束

object InstructionsTypeB { // B 型条件分支的 funct3 编码（比较在 EX 里做，成立才跳）
  val beq = "b000".U // beq funct3=000：rs1 == rs2 时跳
  val bne = "b001".U // bne funct3=001：rs1!= rs2 时跳
  val blt = "b100".U // blt funct3=100：有符号 rs1 < rs2 时跳（注意编码不连续，010/011 不用）
  val bge = "b101".U // bge funct3=101：有符号 rs1 >= rs2 时跳
  val bltu = "b110".U // bltu funct3=110：无符号 rs1 < rs2 时跳
  val bgeu = "b111".U // bgeu funct3=111：无符号 rs1 >= rs2 时跳
} // InstructionsTypeB 结束

// 六种 CSR 运算：001/010/011 使用 rs1 寄存器值，101/110/111 使用 5 位立即数 zimm。
// 规律：funct3[2] 区分寄存器版(0)/立即数版(1)，funct3[1:0] 区分写(01)/置位(10)/清位(11)。
object InstructionsTypeCSR { // SYSTEM 类里 CSR 指令的 funct3 编码，Lab2 新增的核心编码表
  val csrrw = "b001".U // csrrw funct3=001：rd=CSR旧值，CSR=rs1（直接覆盖写）
  val csrrs = "b010".U // csrrs funct3=010：rd=CSR旧值，CSR=旧值|rs1（把 rs1 中为 1 的位在 CSR 里置 1）
  val csrrc = "b011".U // csrrc funct3=011：rd=CSR旧值，CSR=旧值&~rs1（把 rs1 中为 1 的位在 CSR 里清 0）
  val csrrwi = "b101".U // csrrwi funct3=101：同 csrrw，但源操作数是零扩展的 5 位 zimm 而不是寄存器
  val csrrsi = "b110".U // csrrsi funct3=110：同 csrrs，源操作数是 zimm；典型用法 csrrsi x0, mstatus, 8 置 MIE 位
  val csrrci = "b111".U // csrrci funct3=111：同 csrrc，源操作数是 zimm；典型用法清 MIE 位关中断
} // InstructionsTypeCSR 结束；funct3=000 和 100 不是 CSR 指令（000 是 ecall/ebreak/mret 一类）

object InstructionsNop { // 整条指令的完整机器码常量（不是 opcode），供需要精确匹配整条指令的地方用
  val nop = 0x00000013L.U(Parameters.DataWidth) // nop 机器码 0x00000013 = addi x0,x0,0；L 后缀是 Scala Long 字面量，.U(32.W) 明确 32 位宽
} // InstructionsNop 结束

object InstructionsRet { // 返回类特殊指令的完整机器码，CLINT 靠整条匹配识别 mret
  val mret = 0x30200073L.U(Parameters.DataWidth) // mret=0x30200073：opcode=0x73、funct3=000、[31:20]=0x302；从中断返回，PC<=mepc，MIE<=MPIE
  val ret = 0x00008067L.U(Parameters.DataWidth) // ret=0x00008067 = jalr x0, 0(x1)：普通函数返回的伪指令机器码，跳回 ra(x1) 且不写 rd
} // InstructionsRet 结束

object InstructionsEnv { // 环境类特殊指令的完整机器码，CLINT 靠整条匹配识别
  val ecall = 0x00000073L.U(Parameters.DataWidth) // ecall=0x00000073：opcode=0x73、funct3=000、[31:20]=0x000；主动陷入，mcause=0xB（M 模式 ecall）
  val ebreak = 0x00100073L.U(Parameters.DataWidth) // ebreak=0x00100073：与 ecall 只差 [31:20]=0x001；断点陷入，mcause=3
} // InstructionsEnv 结束；注意 ecall/ebreak/mret 的 rd/rs1 字段都是 0，这一点后面 reg_write_enable 要用到

object ALUOp1Source { // 控制信号编码：ALU 第一个操作数选哪一路（1 位）
  val Register = 0.U(1.W) // 编码 0：选 rs1 寄存器值（大多数指令：运算、访存算地址、jalr）
  val InstructionAddress = 1.U(1.W) // 编码 1：选当前指令地址 PC（auipc、分支、jal 要算 PC+偏移）
} // ALUOp1Source 结束；.U(1.W) 显式指定 1 位宽，避免位宽推断不一致

object ALUOp2Source { // 控制信号编码：ALU 第二个操作数选哪一路（1 位）
  val Register = 0.U(1.W) // 编码 0：选 rs2 寄存器值（只有 R/M 型两个操作数都在寄存器里）
  val Immediate = 1.U(1.W) // 编码 1：选译码器拼好的立即数（其余指令：I/L/S/B/J/U 型）
} // ALUOp2Source 结束

// CSR 新增写回数据源，选择 CSR 旧值供普通寄存器 rd 写入。
object RegWriteSource { // 控制信号编码：写回 rd 的数据选哪一路（2 位，共四路）
  val ALUResult = 0.U(2.W) // 编码 00：选 ALU 结果（普通运算、lui/auipc 的结果也走这条）
  val Memory = 1.U(2.W) // 编码 01：选访存读回的数据（load 类）
  val CSR = 2.U(2.W) // 编码 10：选 CSR 旧值，Lab2 新增（Lab1 里此行被注释掉）；CSR 指令把旧值写进 rd 就靠它
  val NextInstructionAddress = 3.U(2.W) // 编码 11：选 PC+4（jal/jalr 把返回地址写进 rd）
} // RegWriteSource 结束；WB 模块按这个编码做四选一

class InstructionDecode extends Module { // 译码器模块定义：extends Module 是 Chisel 硬件模块的固定写法
  val io = IO(new Bundle { // io 是模块的端口集合；Bundle 把多个端口打包，方向以本模块视角定义
    val instruction = Input(UInt(Parameters.InstructionWidth)) // 输入：当前 32 位指令，来自 IF；InstructionWidth=32.W

    val regs_reg1_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：源寄存器 rs1 的编号（5 位，0~31），送寄存器堆读口 1
    val regs_reg2_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：源寄存器 rs2 的编号（5 位），送寄存器堆读口 2
    val ex_immediate = Output(UInt(Parameters.DataWidth)) // 输出：拼好并扩展到 32 位的立即数，送 EX 做 ALU 操作数/跳转偏移
    val ex_aluop1_source = Output(UInt(1.W)) // 输出：ALU 操作数 1 选择信号（0=rs1，1=PC），送 EX
    val ex_aluop2_source = Output(UInt(1.W)) // 输出：ALU 操作数 2 选择信号（0=rs2，1=立即数），送 EX
    val memory_read_enable = Output(Bool()) // 输出：是否读内存（只有 load 类为 1），送 MEM；Bool 就是 1 位布尔信号
    val memory_write_enable = Output(Bool()) // 输出：是否写内存（只有 store 类为 1），送 MEM
    val wb_reg_write_source = Output(UInt(2.W)) // 输出：写回数据来源编码（见 RegWriteSource），送 WB
    val reg_write_enable = Output(Bool()) // 输出：是否写通用寄存器 rd，送寄存器堆写口
    val reg_write_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：要写的通用寄存器编号 rd（5 位），送寄存器堆写口
    val csr_reg_write_enable = Output(Bool()) // 输出（Lab2 新增）：是否写 CSR，送 CSR 模块；只有六种 CSR 指令为 1
    val csr_reg_address = Output(UInt(Parameters.DataWidth)) // 输出（Lab2 新增）：CSR 地址，送 CSR 模块；端口声明 32 位但实际只有低 12 位有效（见下面赋值处说明）
  }) // io 端口定义结束；注意本模块全是组合逻辑，输出随指令同拍变化，没有时钟状态
  // RISC-V 固定字段切片：opcode[6:0]、funct3[14:12]、rs1/zimm[19:15]、CSR 地址[31:20]。
  // 字段位置对所有指令格式固定，这是 RISC-V 编码设计的好处：不用先知道指令类型就能切字段。
  val opcode = io.instruction(6, 0) // 取指令[6:0] 共 7 位 opcode：决定指令大类；Chisel 切片写法 (高位, 低位)，含两端
  val funct3 = io.instruction(14, 12) // 取指令[14:12] 共 3 位 funct3：同一 opcode 内再细分（如六种 CSR 运算、五种 load）
  val funct7 = io.instruction(31, 25) // 取指令[31:25] 共 7 位 funct7：区分 add/sub、srl/sra、R 型/M 扩展；本模块切了但没用（EX/ALUControl 自己再切），属于冗余定义
  val rd = io.instruction(11, 7) // 取指令[11:7] 共 5 位 rd：目的寄存器编号；本模块后面直接用 io.instruction(11,7) 赋值，此 val 实际未被引用，冗余定义
  val rs1 = io.instruction(19, 15) // 取指令[19:15] 共 5 位 rs1：第一个源寄存器编号；CSR 立即数版里这 5 位改作 zimm 立即数，位置不变
  val rs2 = io.instruction(24, 20) // 取指令[24:20] 共 5 位 rs2：第二个源寄存器编号；I 型里这段是立即数的一部分，但照样切出来送读口，读出值不用即可

  // 对 CSR 立即数指令，此处仍给出 rs1 地址，但 EX 会使用指令里的 zimm 而不是该端口的数据。
  io.regs_reg1_read_address := Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1) // Mux(条件, 真值, 假值) 是二选一选择器；=== 是硬件相等比较（生成比较电路），区别于 Scala 的 ==；lui 强制读 x0=0，使 ALU 算 0+立即数，其余指令正常读 rs1
  io.regs_reg2_read_address := rs2 // 读口 2 地址直接给 rs2 字段；不需要 rs2 的指令读出的值会被下游忽略，无副作用
  // 普通 load/store/branch/jump 的立即数扩展；CSR zimm 无需走这里，EX 直接提取。
  // 立即数在指令里被拆散存放（为的是让 rs1/rs2/rd 位置固定），这里按格式重新拼回并扩展到 32 位。
  val immediate = MuxLookup( // MuxLookup(key, 默认值, 查找表)：按 opcode 查表选拼接方式，没匹配上用默认值
    opcode, // 查找键就是 7 位 opcode
    Cat(Fill(20, io.instruction(31)), io.instruction(31, 20)), // 默认值：12 位立即数[31:20] 符号扩展；Fill(20, 符号位) 把 bit31 复制 20 份作高位，Cat 把高低两段拼接（左边是高位）；12+20=32 位
    IndexedSeq( // 查找表：一串 opcode -> 立即数拼接表达式；IndexedSeq 是 Scala 有序集合字面量
      InstructionTypes.I -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // I 型：立即数[11:0]=指令[31:20]，符号位 bit31 重复 21 次 + 低 11 位[30:20]，共 32 位；与默认式等价只是写法不同
      InstructionTypes.L -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // L 型（load 偏移）：格式同 I 型，12 位有符号偏移，符号扩展
      Instructions.jalr -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // jalr 偏移：同 I 型 12 位有符号数，目标=rs1+此偏移
      InstructionTypes.S -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 25), io.instruction(11, 7)), // S 型：立即数被拆成[31:25] 和[11:7] 两段（中间让位给 rs2/rs1/funct3），拼回 12 位再符号扩展；21+6+5=32
      InstructionTypes.B -> Cat(Fill(20, io.instruction(31)), io.instruction(7), io.instruction(30, 25), io.instruction(11, 8), 0.U(1.W)), // B 型：13 位分支偏移，bit12=指令[31]、bit11=指令[7]、bit[10:5]=[30:25]、bit[4:1]=[11:8]、bit0 恒 0（指令 2 字节对齐，偏移必为偶数）；符号位重复 20 次，20+1+6+4+1=32
      Instructions.lui -> Cat(io.instruction(31, 12), 0.U(12.W)), // lui：20 位立即数放高位[31:12]，低 12 位补 0，不做符号扩展（它本身就是高位部分）
      Instructions.auipc -> Cat(io.instruction(31, 12), 0.U(12.W)), // auipc：立即数拼法同 lui，区别在 EX 里 ALU 操作数 1 选 PC，算 PC+此值
      Instructions.jal -> Cat(Fill(12, io.instruction(31)), io.instruction(19, 12), io.instruction(20), io.instruction(30, 21), 0.U(1.W)) // J 型：21 位跳转偏移，bit20=指令[31]、bit[19:12]=[19:12]、bit11=指令[20]、bit[10:1]=[30:21]、bit0 恒 0；符号位重复 12 次，12+8+1+10+1=32
    ) // 查找表结束；CSR 指令 opcode=0x73 不在表中，落到默认值，但 EX 算 CSR 新值时不用这个 immediate，所以无影响
  ) // MuxLookup 结束，immediate 是组合逻辑信号，随指令同拍出结果
  io.ex_immediate := immediate // 把拼好的 32 位立即数送 EX；:= 是 Chisel 硬件连接赋值（连线），不是 Scala 变量赋值
  io.ex_aluop1_source := Mux( // 决定 ALU 操作数 1 选 PC 还是 rs1
    opcode === Instructions.auipc || opcode === InstructionTypes.B || opcode === Instructions.jal, // 条件：auipc/分支/jal 三类要算 PC+偏移；|| 是硬件或，三个比较结果任一为真即选 PC
    ALUOp1Source.InstructionAddress, // 条件真：编码 1，EX 选当前指令地址 PC 作操作数 1
    ALUOp1Source.Register // 条件假：编码 0，EX 选 rs1 寄存器值；jalr 也走这里，因为它算 rs1+偏移
  ) // Mux 结束；注意分支即使条件不成立也先算好目标地址，跳不跳由 EX 的 jump_flag 决定
  io.ex_aluop2_source := Mux( // 决定 ALU 操作数 2 选 rs2 还是立即数
    opcode === InstructionTypes.RM, // 条件：只有 R/M 型（opcode=0110011）第二个操作数在寄存器里
    ALUOp2Source.Register, // 条件真：编码 0，选 rs2
    ALUOp2Source.Immediate // 条件假：编码 1，选立即数；CSR 指令也落这里，但 CSR 新值不走 ALU，所以无影响
  ) // Mux 结束
  io.memory_read_enable := opcode === InstructionTypes.L // 只有 load 类读内存；比较结果直接就是 1 位使能信号，送 MEM
  io.memory_write_enable := opcode === InstructionTypes.S // 只有 store 类写内存；load/store 不可能同拍，两使能互斥
  // CSR 指令把 CSR 旧值写回通用寄存器，所以 WB 应选择 RegWriteSource.CSR。
  io.wb_reg_write_source := MuxLookup( // 按 opcode 查表决定写回 rd 的数据来源
    opcode, // 查找键 opcode
    RegWriteSource.ALUResult, // 默认编码 00：写 ALU 结果（普通运算、lui、auipc 都走默认）
    IndexedSeq( // 特殊来源的查找表
      InstructionTypes.L -> RegWriteSource.Memory, // load 类：编码 01，写访存读回并扩展好的数据
      Instructions.jal -> RegWriteSource.NextInstructionAddress, // jal：编码 11，写 PC+4 作为返回地址
      Instructions.jalr -> RegWriteSource.NextInstructionAddress, // jalr：编码 11，同样写 PC+4
      Instructions.csr -> RegWriteSource.CSR // SYSTEM 类：编码 10，写 CSR 旧值，Lab2 新增行；ecall/ebreak/mret 也命中此项，但它们的 rd 字段为 0，写 x0 被寄存器堆丢弃，无可见副作用
    ) // 查找表结束
  ) // MuxLookup 结束
  io.reg_write_enable := (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) || // 写 rd 的指令清单（前两类）：R/M 型、I 型立即数运算都要写 rd；表达式跨行，|| 连接
    (opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) || // 继续：load、auipc、lui 写 rd
    (opcode === Instructions.jal) || (opcode === Instructions.jalr) || (opcode === Instructions.csr) // 继续：jal/jalr 写返回地址，SYSTEM 类写 CSR 旧值；store/分支/fence 不在清单里，不写 rd；ecall 等 rd=0 写 x0 无害（见上）
  io.reg_write_address := io.instruction(11, 7) // 写地址就是 rd 字段[11:7]，直接切片送寄存器堆；与上面 val rd 等价，这里没用那个 val
  // CSR 独立编址为 12 位，与 MMIO 内存地址完全不同。
  io.csr_reg_address := io.instruction(31,20) // CSR 地址=指令[31:20] 共 12 位（如 mstatus=0x300、mie=0x304、mtvec=0x305、mscratch=0x340、mepc=0x341、mcause=0x342）；端口是 32 位，12 位值连上去自动零扩展高位，CSR 模块端口是 12 位，CPU.scala 连线时取低 12 位
  // 教学实现仅按 6 种 funct3 允许 CSR 写入；尚未完整区分 rs1=x0/zimm=0 的无写副作用规则。
  io.csr_reg_write_enable := (opcode === Instructions.csr) && ( // CSR 写使能 = 是 SYSTEM 类 && funct3 是六种 CSR 运算之一；&& 是硬件与，括号里是 funct3 清单
    funct3 === InstructionsTypeCSR.csrrw || funct3 === InstructionsTypeCSR.csrrwi || // csrrw(001)/csrrwi(101)：覆盖写类允许写 CSR
      funct3 === InstructionsTypeCSR.csrrs || funct3 === InstructionsTypeCSR.csrrsi || // csrrs(010)/csrrsi(110)：置位类允许写 CSR
      funct3 === InstructionsTypeCSR.csrrc || funct3 === InstructionsTypeCSR.csrrci // csrrc(011)/csrrci(111)：清位类允许写 CSR；funct3=000(ecall/ebreak/mret)和 100 不在清单，使能为 0，不会误写 CSR
    ) // funct3 清单括号结束；与标准 RISC-V 的差异：规范要求 csrrs/csrrc 在 rs1=x0、csrrsi/csrrci 在 zimm=0 时不写 CSR（纯读），本实现照样写，但写回的是旧值本身（旧|0、旧&~0 都等于旧），数值不变，仅对只读 CSR 等副作用场景不严格
} // InstructionDecode 模块结束；全文件纯组合逻辑，指令一变所有控制信号同拍跟着变
