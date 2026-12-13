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
================================================================================
文件头 · InstructionDecode.scala（译码阶段 ID，单周期 CPU 的第二阶段）
================================================================================

译码是 CPU 的“指挥官”：它拿到取指阶段送来的 32 位机器指令，只看指令
本身的编码（不看任何数据），就决定这条指令接下来该怎么执行——读哪两个
寄存器、立即数是多少、ALU 两个操作数各从哪来、要不要读/写内存、结果
从哪写回、要不要写寄存器、写哪个寄存器。这些决定以控制信号的形式发给
后面各个阶段。本模块是纯组合逻辑、没有寄存器：指令一到，控制信号立刻
产生，同一周期内后面的阶段就能照着干活。
本文件前半部分是一大批编码常量定义（各种 opcode、funct3 的取值表），
它们被全 CPU 共用（执行、访存模块也引用这里的常量），相当于整个工程的
“指令编码字典”；后半部分才是译码模块本体。
注意 lab1 的范围：只实现 RV32I 的算术逻辑、访存、分支跳转子集。文件里
虽然定义了 CSR、M 扩展（乘除法）、ecall/mret 等常量，但 lab1 的译码
逻辑并不处理它们（那是 lab2 及以后的内容），遇到这类指令控制信号会
落到默认值，基本相当于不写寄存器、不访存地空转过去。


instruction 取指阶段送来的当前 32 位机器指令原文，本模块唯一的输入。


regs_reg1_read_address 告诉寄存器堆读哪个寄存器当 rs1（5 位编号）。
regs_reg2_read_address 告诉寄存器堆读哪个寄存器当 rs2（5 位编号）。
ex_immediate 提取并扩展好的 32 位立即数，送执行阶段。
ex_aluop1_source 1 位：ALU 操作数 1 选寄存器（0）还是 PC（1）。
ex_aluop2_source 1 位：ALU 操作数 2 选寄存器（0）还是立即数（1）。
memory_read_enable 是否读数据内存（只有 load 指令为真）。
memory_write_enable 是否写数据内存（只有 store 指令为真）。
wb_reg_write_source 2 位：写回寄存器的数据选 ALU 结果（0）、内存
数据（1）还是 PC+4 返回地址（3）。
reg_write_enable 是否把结果写回通用寄存器。
reg_write_address 写回哪个寄存器（即指令的 rd 字段，5 位）。


上游：instruction 来自取指模块 InstructionFetch。
下游：两个读地址送寄存器堆 RegisterFile；立即数和两个操作数来源信号
送执行模块 Execute；两个访存使能送访存模块 MemoryAccess；
写回来源送写回模块 WriteBack；写使能和写地址送寄存器堆。


[31:25] funct7（7 位） [24:20] rs2（5 位） [19:15] rs1（5 位）
[14:12] funct3（3 位） [11:7] rd（5 位） [6:0] opcode（7 位）
因为 rs1/rs2/rd 位置固定，译码器不用先判断指令格式就能把寄存器编号
送去读寄存器堆；立即数字段则随格式变化、位置散乱，需要专门拼接。


Q1：译码为什么只看 opcode 就能产生大部分控制信号，不看 funct3？
A1：操作数来源、访存使能、写回来源、是否写寄存器这些“数据通路走向”
只由指令大类（格式）决定；funct3 决定的是大类内部做哪种具体运算
或读写多少字节，那分别由 ALUControl 和访存模块去看。
Q2：立即数为什么要符号扩展？lui 为什么不扩展？
A2：I/S/B/J 型的立即数是有符号偏移量（如向后跳转的负偏移），扩展时
把符号位复制填满高位才能保持数值不变；lui/auipc 的立即数是高位
部分本身，低 12 位补 0 才是它的定义，没有符号扩展一说。
Q3：lui 明明没有 rs1，为什么读地址要强制改成 0？
A3：借通路技巧：让 ALU 算 x0 加立即数，即 0 加立即数，结果正好是
lui 要的值，不必为 lui 单加一条直通线；x0 恒为 0 保证结果正确。
Q4：sw 和 beq 的 wb_reg_write_source 算出来是 ALUResult，会误写吗？
A4：不会：这两类指令 reg_write_enable 为假，写回数据选哪一路都不会
真正写进寄存器，信号值只是无害的默认值。
================================================================================

0x002081B3
0000 0000 0010 0000 1000 0001 1011 0011

R型指令 0000000 00010 00001 000 00011 0110011
funct7 rs2 rs1 funct3 rd opcode

这条指令是 add x3, x1, x2：opcode=0110011（R 型运算），rd=00011（x3），
funct3=000（加减类），rs1=00001（x1），rs2=00010（x2），funct7=0000000
（最高位段为 0 表示 add，为 0100000 则表示 sub）。
切字段时按位段取，如 val rd = io.instruction(11, 7) 取 11 到 7 位。
注：此处字段标注顺序已按位段从高到低更正（funct7 在最高位、opcode
在最低位），早期注释把顺序写反了，以本版为准。
*/

package riscv.core // 包名：核心模块都在 riscv.core 包；本文件定义的编码常量被同包的 Execute、MemoryAccess 等直接引用

import chisel3._ // 导入 Chisel 核心：Module、IO、Bundle、Input/Output、UInt、Bool、Mux、=== 比较、:= 连接等
import chisel3.util._ // 导入 util 工具集：本文件用到 MuxLookup（按 opcode 查表选立即数拼接方式）、Cat（位拼接）、Fill（把一位重复多次，用于符号扩展）
import riscv.Parameters // 导入全局参数：InstructionWidth=32.W、DataWidth=32.W、PhysicalRegisterAddrWidth=5.W 等位宽常量

// ============================================================================
// 下面到 InstructionDecode 类之前，全是编码常量表（“字典”）。
// object 是 Scala 的单例对象，这里当作常量的命名空间用，如
// InstructionTypes.RM 表示 R 型 opcode。每个 val 是一个 Chisel 无符号
// 硬件常量："b0110011".U 表示二进制字面量转硬件常量，.U 是后缀；
// 0.U、1.U 是十进制写法。把魔法数命名成常量，是为了代码里写
// opcode === InstructionTypes.RM 而不是 opcode === "b0110011".U，
// 可读且不易写错位宽。这些常量在生成电路时就是固定的比特模式，
// 比较器拿指令字段与它们逐位比对。
// ============================================================================

object InstructionTypes { // 按 opcode 区分的指令大类（格式类别）：同一大类的指令数据通路走向相同，译码主要靠它产生控制信号
val L = "b0000011".U // L 型（Load）：加载指令大类 opcode=0000011，包含 lb/lh/lw/lbu/lhu；这里的 "b..." 表示二进制常量，.U 将其表示为 Chisel 的无符号硬件常量
val I = "b0010011".U // I 型（Immediate）：立即数运算大类 opcode=0010011，包含 addi/slti/xori/ori/andi/slli/srli/srai 等
val S = "b0100011".U // S 型（Store）：存储指令大类 opcode=0100011，包含 sb/sh/sw；注意它没有 rd 字段，[11:7] 位置放的是立即数低位
val RM = "b0110011".U // R 型与 M 扩展共用的 opcode=0110011：R 型是寄存器-寄存器运算（add/sub 等），M 扩展是乘除法，靠 funct7 区分（funct7=0000001 为 M 扩展）；lab1 只实现 R 型部分
val B = "b1100011".U // B 型（Branch）：条件分支大类 opcode=1100011，包含 beq/bne/blt/bge/bltu/bgeu；同样没有 rd，立即数散布在多个位置
} // L 对应加载数据，I 对应立即数运算，S 对应存储数据，RM 对应寄存器运算（及乘除法），B 对应分支跳转，后续译码逻辑会逐个用到

object Instructions { // 同样是 opcode 常量，但这里是“一条指令独占一个 opcode”的特殊指令，不属于上面的大类
val lui = "b0110111".U // lui（Load Upper Immediate）：把 20 位立即数左移 12 位写入 rd，opcode=0110111，U 型格式
val nop = "b0000001".U // 名为 nop 的常量值 0000001；注意它并不是标准 NOP 的 opcode（标准 NOP 是整条指令 0x00000013 即 addi x0, x0, 0，opcode 为 0010011），lab1 中此常量未被任何逻辑使用，见下方说明块
val jal = "b1101111".U // jal（Jump And Link）：无条件跳转并把返回地址 PC+4 写入 rd，opcode=1101111，J 型格式，目标为 PC 加偏移
val jalr = "b1100111".U // jalr（Jump And Link Register）：寄存器间接跳转，目标为 rs1 加偏移，返回地址同样写入 rd，opcode=1100111，I 型格式
val auipc = "b0010111".U // auipc（Add Upper Immediate to PC）：把 PC 加上左移 12 位的立即数写入 rd，opcode=0010111，U 型格式，常与 jalr 配合做远距离跳转或取地址
val csr = "b1110011".U // CSR/系统指令大类 opcode=1110011（SYSTEM）：包含 csrrw 等 CSR 访问和 ecall/ebreak/mret；lab1 不处理，为 lab2 预留
val fence = "b0001111".U // fence 内存屏障指令 opcode=0001111（MISC-MEM）；单周期无缓存实现里无需任何动作，lab1 不处理
} // lui 对应加载高位立即数，jal 对应跳转并链接，jalr 对应寄存器间接跳转并链接，auipc 对应 PC 加高位立即数，csr 对应控制状态寄存器/系统指令，fence 对应内存屏障
/* 关于 Instructions.nop 的澄清（更正早期注释的错误说法）：
它的值是 7 位的 0000001，既不是标准 NOP 的 opcode，也不是一条完整指令。
标准 NOP 是整条 32 位指令 0x00000013，汇编写法 addi x0, x0, 0：
opcode=0010011（I 型）、rd=0、funct3=000、rs1=0、立即数=0，执行效果是
把 x0 加 0 再写回 x0，而 x0 恒为 0，所以什么都不改变。
本常量在 lab1 代码中没有任何地方引用，属于框架预留/遗留定义；
真正表示 NOP 整条指令的是下面 InstructionsNop.nop = 0x00000013。
验收时若被问到，要能区分“opcode 常量”和“整条指令机器码”这两个层次。
*/
object InstructionsTypeL { // 加载指令的 funct3 编码表：同一个 L 型 opcode 下，靠 funct3 区分读多少字节、如何扩展；访存模块 MemoryAccess 引用这张表
val lb = "b000".U // lb（Load Byte）：读 1 字节，符号扩展到 32 位，funct3=000
val lh = "b001".U // lh（Load Halfword）：读 2 字节半字，符号扩展，funct3=001
val lw = "b010".U // lw（Load Word）：读 4 字节整字，无需扩展，funct3=010
val lbu = "b100".U // lbu（Load Byte Unsigned）：读 1 字节，零扩展，funct3=100；与 lb 只差最高位，这一位正是“无符号”标志
val lhu = "b101".U // lhu（Load Halfword Unsigned）：读 2 字节半字，零扩展，funct3=101
} // lb 对应加载字节，lh 对应加载半字，lw 对应加载字，lbu 对应加载无符号字节，lhu 对应加载无符号半字；funct3=011、110、111 在 RV32I 中未定义

object InstructionsTypeI { // I 型立即数运算的 funct3 编码表：ALUControl 引用这张表决定做哪种运算；这里用十进制 0.U 到 7.U 写法，与二进制写法等价
val addi = 0.U // addi：寄存器加立即数，funct3=000
val slli = 1.U // slli：寄存器逻辑左移（移位量在立即数低 5 位），funct3=001
val slti = 2.U // slti：有符号小于比较（rs1 小于立即数则 rd=1），funct3=010
val sltiu = 3.U // sltiu：无符号小于比较，funct3=011；注意立即数仍先符号扩展再按无符号比较，这是 RISC-V 的规定
val xori = 4.U // xori：寄存器与立即数异或，funct3=100
val sri = 5.U // sri：右移类统称，funct3=101；再靠 funct7 的 bit5（指令 bit30）区分 srli 逻辑右移（0）和 srai 算术右移（1）
val ori = 6.U // ori：寄存器与立即数或，funct3=110
val andi = 7.U // andi：寄存器与立即数与，funct3=111
} // addi 对应立即数加法，slli 对应立即数左移，slti 对应立即数有符号小于，sltiu 对应立即数无符号小于，xori 对应立即数异或，sri 对应立即数右移，ori 对应立即数或，andi 对应立即数与

object InstructionsTypeS { // S 型存储指令的 funct3 编码表：访存模块引用它决定写多少字节
val sb = "b000".U // sb（Store Byte）：写 1 字节（rs2 低 8 位），funct3=000
val sh = "b001".U // sh（Store Halfword）：写 2 字节半字（rs2 低 16 位），funct3=001
val sw = "b010".U // sw（Store Word）：写 4 字节整字（rs2 全部 32 位），funct3=010
} // sb 对应存储字节，sh 对应存储半字，sw 对应存储字；与 load 的 lb/lh/lw 编码一一对应，好记

object InstructionsTypeR { // R 型寄存器运算的 funct3 编码表：ALUControl 引用它；与 I 型表大体对应，只是操作数换成寄存器
val add_sub = 0.U // add/sub 共用 funct3=000：靠 funct7 的 bit5（指令 bit30）区分，0 为 add、1 为 sub
val sll = 1.U // sll：逻辑左移，移位量取 rs2 低 5 位，funct3=001
val slt = 2.U // slt：有符号小于比较，funct3=010
val sltu = 3.U // sltu：无符号小于比较，funct3=011
val xor = 4.U // xor：异或，funct3=100
val sr = 5.U // sr：右移类统称，funct3=101；靠 funct7 的 bit5 区分 srl 逻辑右移（0）和 sra 算术右移（1）
val or = 6.U // or：或，funct3=110
val and = 7.U // and：与，funct3=111
} // add_sub 对应加减法，sll 对应左移，slt 对应有符号小于，sltu 对应无符号小于，xor 对应异或，sr 对应右移，or 对应或，and 对应与

object InstructionsTypeM { // M 扩展（乘除法）的 funct3 编码表：与 R 型共用 opcode 0110011，靠 funct7=0000001 区分；lab1 的 ALU 不实现乘除法，此表仅为预留定义，未被使用
val mul = 0.U // mul：乘法取低 32 位，funct3=000
val mulh = 1.U // mulh：有符号乘有符号，取高 32 位，funct3=001
val mulhsu = 2.U // mulhsu：有符号乘无符号，取高 32 位，funct3=010
val mulhum = 3.U // 本应是 mulhu（无符号乘无符号取高 32 位，funct3=011），代码里命名为 mulhum，疑为笔误；因未被使用不影响功能，验收时可指出
val div = 4.U // div：有符号除法，funct3=100
val divu = 5.U // divu：无符号除法，funct3=101
val rem = 6.U // rem：有符号取余，funct3=110
val remu = 7.U // remu：无符号取余，funct3=111
} // mul 对应乘法低位，mulh 对应有符号乘法高位，mulhsu 对应有符号乘无符号高位，mulhum 对应无符号乘法高位（应为 mulhu），div 对应有符号除法，divu 对应无符号除法，rem 对应有符号取余，remu 对应无符号取余

object InstructionsTypeB { // B 型条件分支的 funct3 编码表：执行模块 Execute 引用它判断分支条件
val beq = "b000".U // beq（Branch if Equal）：rs1 等于 rs2 则跳，funct3=000
val bne = "b001".U // bne（Branch if Not Equal）：不相等则跳，funct3=001
val blt = "b100".U // blt（Branch if Less Than）：有符号小于则跳，funct3=100
val bge = "b101".U // bge（Branch if Greater or Equal）：有符号大于等于则跳，funct3=101
val bltu = "b110".U // bltu：无符号小于则跳，funct3=110；与 blt 只差 bit1 这一位无符号标志
val bgeu = "b111".U // bgeu：无符号大于等于则跳，funct3=111；funct3=010、011 未定义
} // beq 对应等于跳转，bne 对应不等于跳转，blt 对应有符号小于跳转，bge 对应有符号大于等于跳转，bltu 对应无符号小于跳转，bgeu 对应无符号大于等于跳转

object InstructionsTypeCSR { // CSR 访问指令的 funct3 编码表：opcode 同为 1110011（SYSTEM），lab1 不处理，为 lab2 预留
val csrrw = "b001".U // csrrw：读旧 CSR 值写 rd，同时把 rs1 的值写入 CSR，funct3=001
val csrrs = "b010".U // csrrs：读 CSR 写 rd，并按 rs1 的 1 位把 CSR 对应位置 1，funct3=010
val csrrc = "b011".U // csrrc：读 CSR 写 rd，并按 rs1 的 1 位把 CSR 对应位清 0，funct3=011
val csrrwi = "b101".U // csrrwi：立即数版 csrrw，写入值是 5 位零扩展立即数 uimm，funct3=101
val csrrsi = "b110".U // csrrsi：立即数版 csrrs，funct3=110
val csrrci = "b111".U // csrrci：立即数版 csrrc，funct3=111；funct3=000 是 ecall/ebreak/mret 等特权指令
} // csrrw 对应读写 CSR，csrrs 对应读并置位 CSR，csrrc 对应读并清除 CSR，带 i 的三个是立即数版本

object InstructionsNop { // 整条 NOP 指令的机器码常量（注意与上面 Instructions.nop 的 7 位值不是一回事）
val nop = 0x00000013L.U(Parameters.DataWidth) // NOP 整条指令 = 0x00000013，即 addi x0, x0, 0；0x...L 是 Scala 长整型字面量，.U(DataWidth) 把它转成 32 位硬件常量；取指模块在指令无效时输出它兜底
} // nop 对应空操作指令 NOP 的完整机器码

object InstructionsRet { // 返回类指令的完整机器码常量：需要整条比对而不能只看 opcode 的指令用这种方式定义，lab1 未使用，为 lab2 预留
val mret = 0x30200073L.U(Parameters.DataWidth) // mret：机器模式异常返回指令的完整编码 0x30200073，lab2 处理中断时用
val ret = 0x00008067L.U(Parameters.DataWidth) // ret：实际是 jalr x0, 0(x1) 的伪指令编码 0x00008067，即跳回 ra 寄存器保存的返回地址
} // mret 对应机器模式返回指令，ret 对应函数返回伪指令

object InstructionsEnv { // 环境调用类指令的完整机器码常量，lab1 未使用，为 lab2 预留
val ecall = 0x00000073L.U(Parameters.DataWidth) // ecall：环境调用（触发异常陷入更高特权级），完整编码 0x00000073
val ebreak = 0x00100073L.U(Parameters.DataWidth) // ebreak：断点指令（调试器用），完整编码 0x00100073，与 ecall 只差立即数字段
} // ecall 对应环境调用指令，ebreak 对应断点指令

object ALUOp1Source { // ALU 第一个操作数来源的编码表：1 位选择信号的两个取值，给取值起名字避免代码里出现裸的 0 和 1
val Register = 0.U(1.W) // 编码 0：操作数 1 来自寄存器 rs1 的值；0.U(1.W) 表示 1 位宽的硬件常量 0
val InstructionAddress = 1.U(1.W) // 编码 1：操作数 1 来自指令地址即 PC（auipc、jal、B 型分支用）
} // ALUOp1Source 对应 ALU 的第一个操作数来源，Register 表示来自寄存器（控制信号为 0），InstructionAddress 表示来自指令地址（控制信号为 1）

object ALUOp2Source { // ALU 第二个操作数来源的编码表：同样是 1 位选择信号
val Register = 0.U(1.W) // 编码 0：操作数 2 来自寄存器 rs2 的值（只有 R 型）
val Immediate = 1.U(1.W) // 编码 1：操作数 2 来自立即数（其余所有格式）
} // ALUOp2Source 对应 ALU 的第二个操作数来源，Register 表示来自寄存器（控制信号为 0），Immediate 表示来自立即数（控制信号为 1）

object RegWriteSource { // 写回寄存器数据来源的编码表：2 位选择信号，三种来源用掉三个编码
val ALUResult = 0.U(2.W) // 编码 00：写回 ALU 运算结果（普通运算指令、lui、auipc）
val Memory = 1.U(2.W) // 编码 01：写回内存读出的数据（load 指令）
//val CSR = 2.U(2.W) // 编码 10 预留给 CSR 读出值（lab2 用），lab1 注释掉不用；这行本身是注释、不是代码
val NextInstructionAddress = 3.U(2.W) // 编码 11：写回下一条指令地址 PC+4（jal/jalr 的返回地址）
} // RegWriteSource 对应写回寄存器的来源，ALUResult 表示来自 ALU 结果（控制信号 00），Memory 表示来自内存（控制信号 01），NextInstructionAddress 表示来自下一条指令地址（控制信号 11）

class InstructionDecode extends Module { // 译码模块本体开始；extends Module 表示可综合硬件模块，纯组合逻辑、无寄存器
val io = IO(new Bundle { // io 是本模块全部对外端口；Bundle 打包一束信号，IO(...) 声明为模块接口；方向都站在本模块角度
val instruction = Input(UInt(Parameters.InstructionWidth)) // 输入：当前 32 位机器指令，来自取指模块；本模块唯一的输入，其余全是输出的控制信号

val regs_reg1_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：源寄存器 1 的读地址（5 位编号，0 到 31），送寄存器堆读端口 1；PhysicalRegisterAddrWidth 即 5.W
val regs_reg2_read_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：源寄存器 2 的读地址（5 位编号），送寄存器堆读端口 2
val ex_immediate = Output(UInt(Parameters.DataWidth)) // 输出：提取并扩展好的 32 位立即数，送执行模块；前缀 ex_ 表示送往执行阶段
val ex_aluop1_source = Output(UInt(1.W)) // 输出：ALU 第一个操作数来源选择（1 位），0 表示来自寄存器，1 表示来自指令地址 PC，送执行模块
val ex_aluop2_source = Output(UInt(1.W)) // 输出：ALU 第二个操作数来源选择（1 位），0 表示来自寄存器，1 表示来自立即数，送执行模块
val memory_read_enable = Output(Bool()) // 输出：是否需要从数据内存读取（1 位布尔），只有 load 指令为真，送访存模块
val memory_write_enable = Output(Bool()) // 输出：是否需要向数据内存写入（1 位布尔），只有 store 指令为真，送访存模块
val wb_reg_write_source = Output(UInt(2.W)) // 输出：写回数据来源选择（2 位），00 表示 ALU 结果，01 表示内存数据，11 表示下一条指令地址 PC+4，送写回模块；前缀 wb_ 表示送往写回阶段
val reg_write_enable = Output(Bool()) // 输出：是否写回通用寄存器（1 位布尔），送寄存器堆写使能
val reg_write_address = Output(UInt(Parameters.PhysicalRegisterAddrWidth)) // 输出：写回哪个通用寄存器（5 位编号，即 rd），送寄存器堆写地址
}) // Bundle 定义结束，端口声明完毕

// 下面六行切字段：从指令固定位置截取各字段。io.instruction(高位, 低位)
// 取闭区间位段，硬件上只是挑线命名、不产生逻辑门。注意本模块实际用到
// 的只有 opcode、rs1、rs2；funct3、funct7、rd 切出来但未被下面的逻辑
// 使用（rd 在最后又直接用 io.instruction(11, 7) 取了一次），属于框架
// 预留信号，综合时会被优化掉，不影响功能——验收时可如实说明。
val opcode = io.instruction(6, 0) // 取 opcode：最低 7 位 [6:0]，决定指令大类，是本模块产生全部控制信号的主要依据
val funct3 = io.instruction(14, 12) // 取 funct3：3 位 [14:12]，大类内细分；本模块未使用（ALUControl 和访存模块各自从指令里切）
val funct7 = io.instruction(31, 25) // 取 funct7：最高 7 位 [31:25]，区分 add/sub 等；本模块未使用
val rd = io.instruction(11, 7) // 取 rd：5 位 [11:7]，目的寄存器编号；本模块最后输出写地址时又直接切了一次，此 val 未被引用
val rs1 = io.instruction(19, 15) // 取 rs1：5 位 [19:15]，源寄存器 1 编号；I/S/B/R 等格式位置一致
val rs2 = io.instruction(24, 20) // 取 rs2：5 位 [24:20]，源寄存器 2 编号；只有 R/S/B 型真正有 rs2，其余格式此位置是立即数的一部分
// 拆指令，对指令切片（上面六行就是把 32 位指令按 RISC-V 固定布局拆成字段）


// Mux(条件, 条件成立时的值, 条件不成立时的值) 是 Chisel 的二选一选择器。
// === 是硬件相等比较（生成比较电路输出布尔），不要与 Scala 的 == 混淆。
// 这一行的巧思：lui 没有 rs1 字段（[19:15] 位置是立即数的一部分），
// 若照常把这 5 位当寄存器编号去读，读出的值是随机的，ALU 算
// 随机值加立即数就错了。所以 lui 时强制读 0 号寄存器 x0（恒为 0），
// ALU 算 0 加立即数，结果正好是 lui 要写入 rd 的高位立即数。
// 其余指令照常读 rs1。注意 auipc 不需要这个处理，因为它的操作数 1
// 选的是 PC（见下面 ex_aluop1_source），读出的寄存器值根本不用。
io.regs_reg1_read_address:= Mux(opcode === Instructions.lui, 0.U(Parameters.PhysicalRegisterAddrWidth), rs1) // rs1 读地址：是 lui（opcode=0110111）则选 0 号寄存器（借 x0=0 算 0 加立即数），否则选指令的 rs1 字段；0.U(5.W) 是 5 位宽的 0，与 rs1 位宽一致
// 如果是 lui：第一个读取地址选 0；否则：第一个读取地址选 rs1

io.regs_reg2_read_address:= rs2 // rs2 读地址直接等于指令 rs2 字段：不需要 rs2 的指令（如 addi、lw）读出的值不会被使用（操作数 2 选立即数），所以不必像 lui 那样做特殊处理，读错也无害
// 立即数提取：本模块最复杂的一段。不同格式的立即数字段位置不同，
// 必须按 opcode 查表选择拼接方式。MuxLookup(键, 默认值, 键值对表)：
// 拿 opcode 去表里匹配，命中就输出对应的拼接结果，都不命中输出默认值。
// 工具函数：Cat(a, b,...) 把各段从高位到低位拼成一个数；
// Fill(n, bit) 把某一位重复 n 次，符号扩展就是用符号位 Fill 填满高位。
// 每一行的位宽账都要凑满 32 位，下面逐行验算。
val immediate = MuxLookup( // 定义内部信号 immediate：MuxLookup 根据 opcode 选择对应拼接结果，没有匹配项时采用默认值；它还不是输出，下面再赋给 io.ex_immediate
opcode, // 查表的键：7 位 opcode，决定用哪种格式的拼接方式
Cat(Fill(20, io.instruction(31)), io.instruction(31, 20)), // 默认值：符号位 bit31 重复 20 次拼上 [31:20] 共 20+12=32 位；R 型等没有立即数的指令会落到这里，拼出的数无意义但也无人使用（操作数 2 选寄存器），只是保证信号有确定值
IndexedSeq( // 键值对表开始：每项是 opcode 或大类 -> 该格式的立即数拼接表达式
InstructionTypes.I -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // I 型：立即数是 [31:20] 共 12 位有符号数；写法是符号位重复 21 次拼 [30:20] 的 11 位，共 32 位——等价于把 12 位立即数符号扩展，因为立即数的符号位 bit31 本身被包含在重复的 21 位里
InstructionTypes.L -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // L 型（load）：偏移量格式与 I 型完全相同（[31:20] 12 位有符号偏移），拼接方式照抄 I 型
Instructions.jalr -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 20)), // jalr：偏移量同样是 I 型格式（[31:20]），与基址 rs1 相加得跳转目标，拼接方式相同
InstructionTypes.S -> Cat(Fill(21, io.instruction(31)), io.instruction(30, 25), io.instruction(11, 7)), // S 型（store）：12 位偏移被拆成两段存放——高 7 位在 [31:25]、低 5 位在 [11:7]（借用了 rd 的位置，因为 store 没有 rd）；拼接是符号位重复 21 次加 [30:25] 的 6 位加 [11:7] 的 5 位，共 32 位，符号位 bit31 含在重复段中
InstructionTypes.B -> Cat(Fill(20, io.instruction(31)), io.instruction(7), io.instruction(30, 25), io.instruction(11, 8), 0.U(1.W)), // B 型（分支）：13 位偏移且最低位恒为 0（指令 2 字节对齐，偏移必为偶数，所以编码时省掉最低位）；位段对应关系是偏移[12]=bit31、偏移[11]=bit7、偏移[10:5]=bit30:25、偏移[4:1]=bit11:8、偏移[0]=0；拼接为符号位重复 20 次加 bit7 加 6 位加 4 位加 1 位 0，共 32 位
Instructions.lui -> Cat(io.instruction(31, 12), 0.U(12.W)), // lui：20 位立即数在 [31:12]，低 12 位补 0，即立即数左移 12 位，共 20+12=32 位；这是 U 型定义本身，不做符号扩展
Instructions.auipc -> Cat(io.instruction(31, 12), 0.U(12.W)), // auipc：立即数格式与 lui 相同（[31:12] 左移 12 位），区别在执行时与 PC 相加而非与 0 相加
Instructions.jal -> Cat(Fill(12, io.instruction(31)), io.instruction(19, 12), io.instruction(20), io.instruction(30, 21), 0.U(1.W)) // jal：21 位偏移且最低位恒为 0，位段被打散存放以复用其他格式的走线——偏移[20]=bit31、偏移[19:12]=bit19:12、偏移[11]=bit20、偏移[10:1]=bit30:21、偏移[0]=0；拼接为符号位重复 12 次加 8 位加 1 位加 10 位加 1 位 0，共 32 位
) // 键值对表结束：覆盖 I/L/S/B/U/J 全部有立即数的格式
) // MuxLookup 结束：immediate 信号定义完毕
/*
MuxLookup 的结构：
val immediate = MuxLookup(
opcode,
默认值,
IndexedSeq(
类别1 -> 对应立即数,
类别2 -> 对应立即数,
...
)
)
Fill(n, bit) 将某一位重复 n 次。Cat(a, b) 把 a 放在高位、b 放在低位，拼成一个数。
| 指令类别 | 立即数构造 |
| I、L、jalr | 提取 [31:20]，符号扩展到 32 位 |
| S | 拼接 [31:25]、[11:7]，再符号扩展 |
| B | 按分支编码重新拼接，最低位补 0，再符号扩展 |
| lui、auipc | 取 [31:12]，低 12 位补 0 |
| jal | 按跳转编码重新拼接，最低位补 0，再符号扩展 |
为什么 B 型和 J 型的立即数位段这么散？这是 RISC-V 编码的刻意设计：
尽量让各格式中相同含义的位落在相同位置（如符号位永远在 bit31、
立即数低位尽量对齐），使硬件走线复用、译码电路更简单，代价是
拼接时要按表重组——本段代码就是在做这个重组。
*/



io.ex_immediate:= immediate // 把上面拼好的 32 位立即数输出给执行模块；中间隔一个内部信号 immediate 只是为了代码可读，硬件上就是一根线
// 操作数 1 来源（框架给好、非补全部分）：auipc、jal、B 型分支这三类
// 要算 PC 加立即数（auipc 的结果、jal 与分支的跳转目标），所以选 PC；
// 其余指令操作数 1 都是 rs1 的值（lui 时读的是 x0=0），选寄存器。
// 条件是三个 opcode 比较用 ||（或）连接，任一成立即选 PC。
// 注意 jalr 不在其中：它的目标是 rs1 加立即数，操作数 1 选寄存器。
io.ex_aluop1_source:= Mux( // 操作数 1 来源二选一：Mux(条件, 真值, 假值)，结果是 1 位编码
opcode === Instructions.auipc || opcode === InstructionTypes.B || opcode === Instructions.jal, // 条件：是 auipc（0010111）或 B 型分支（1100011）或 jal（1101111）三者之一吗
ALUOp1Source.InstructionAddress, // 条件为真输出编码 1：ALU 操作数 1 选指令地址 PC
ALUOp1Source.Register // 条件为假输出编码 0：ALU 操作数 1 选寄存器 rs1 的值
) // Mux 结束：ex_aluop1_source 赋值完毕
/*
| 指令 | ALU 要计算什么 | 第一个输入 |
| add | 寄存器值 + 寄存器值 | 寄存器 |
| addi | 寄存器值 + 立即数 | 寄存器 |
| lw、sw | 基址寄存器值 + 偏移量 | 寄存器 |
| auipc | PC + 立即数 | PC |
| B 类分支 | PC + 分支偏移量 | PC |
| jal | PC + 跳转偏移量 | PC |
| jalr | 基址寄存器值 + 偏移量（规范还要求清除结果最低位，本设计未做） | 寄存器 |
*/




// ==========================================================================
// lab1(InstructionDecode)：四个控制信号的生成
// --------------------------------------------------------------------------
// 以下 4 个信号是 lab1 要求补全的译码输出：ex_aluop2_source、
// memory_read_enable、memory_write_enable、wb_reg_write_source。
// 一句话总括：四个信号全部只看 opcode、不看 funct3，因为它们决定的是
// “数据通路往哪走”（大类问题），而 funct3 决定的是“大类内部做哪种
// 具体运算/读写多少字节”（细节问题，归 ALUControl 和访存模块管）。
//
//
// 追问 1：为什么 ex_aluop2_source 只判断是不是 R 型，反过来写行不行？
// 答：因为选寄存器的只有 R 型一种，选立即数的是其余全部格式，
// 判断“是不是 R 型”只需一次比较；反过来枚举 I/L/S/B/J/U 全部格式
// 要比较六七次且容易漏。原则是：哪边集合小就判断哪边，另一边默认。
// 追问 2：lui/auipc 的操作数 2 是什么？
// 答：立即数（已左移 12 位）。lui 算 0 加立即数，auipc 算 PC 加
// 立即数，所以两者 ex_aluop2_source 都是 Immediate，靠默认分支
// 自动得到，不需要单独判断。
// 追问 3：memory_read_enable 和 memory_write_enable 会同时为真吗？
// 答：不会。一条指令的 opcode 只有一个值，不可能既等于 L 型
// 0000011 又等于 S 型 0100011；RISC-V 也没有一条指令同时读写内存。
// 访存模块里读分支优先于写分支只是兜底写法。
// 追问 4：wb_reg_write_source 为什么先判 load、再判 jal/jalr？
// 答：三类来源互斥，顺序其实不影响结果；嵌套 Mux 必须有个先后，
// 先判 load 是因为它最特殊（结果不在 ALU 里），再判跳转（返回地址），
// 最后默认 ALU 结果覆盖其余全部指令，包括不写寄存器的 sw/beq
// （它们 reg_write_enable 为假，选什么都无害）。
// 追问 5：jal/jalr 写回的为什么是 PC+4 而不是跳转目标？
// 答：jal/jalr 是函数调用指令，rd 里要保存的是“调用结束后回来继续
// 执行的地址”，即当前指令的下一条 PC+4；跳转目标是去执行被调函数
// 的地址，由执行模块算出送取指，两者不要混淆。PC+4 由写回模块算。
// 追问 6：这四个信号里哪个错了最容易被测试发现？
// 答：memory_write_enable 若误判，store 写不进内存、或普通指令
// 误写内存破坏数据，斐波那契/快排等程序立刻出错；ex_aluop2_source
// 错了则 addi 会拿寄存器值当立即数，几乎所有指令结果都错。
// ==========================================================================


/* 究竟要补什么，从前面来看，很明显补充对 ALU 第二个操作数来源的判断：
| 指令 | ALU 计算 | 第二个输入 |
| add x3, x1, x2 | x1 + x2 | 寄存器 |
| sub x3, x1, x2 | x1 - x2 | 寄存器 |
| addi x3, x1, 5 | x1 + 5 | 立即数 |
| lw x3, 8(x1) | 地址为 x1 + 8 | 立即数 |
| sw x3, 8(x1) | 地址为 x1 + 8 | 立即数 |
| beq x1, x2, offset | 目标地址为 PC + offset | 立即数 |
| jal | 目标地址为 PC + offset | 立即数 |
*/

// 操作数 2 的来源只由指令“格式”决定，与具体做哪种运算无关：
// R 型（opcode 0110011）两个操作数都在寄存器里；其余格式（I / L / S / B / J）
// 的第二个操作数一定是立即数，所以只用 opcode 判断一次就够了，不用看 funct3。
// 补充：U 型（lui/auipc）同样走默认分支选立即数；CSR 等 lab1 不处理的
// 指令也落到默认选立即数，但它们不写寄存器、不访存，所以无害。
io.ex_aluop2_source:= Mux( // 操作数 2 来源二选一：Mux(条件, 真值, 假值)，输出 1 位编码送执行模块
opcode === InstructionTypes.RM, // 条件：是 R 型（opcode=0110011）吗？只有 R 型的第二个操作数在寄存器里
ALUOp2Source.Register, // 条件为真输出编码 0：ALU 操作数 2 选寄存器 rs2 的值（如 add x3, x1, x2 里的 x2）
ALUOp2Source.Immediate // 条件为假输出编码 1：ALU 操作数 2 选立即数（addi 的常数、lw/sw 的偏移、B/jal 的跳转偏移、lui/auipc 的高位立即数）
) // Mux 结束：ex_aluop2_source 赋值完毕
/*
| 指令类别 | 读取数据内存 | 写入数据内存 |
| L，例如 lw | 是 | 否 |
| S，例如 sw | 否 | 是 |
| 算术、分支、跳转等 | 否 | 否 |
*/
// 访存使能只由 opcode 决定：L 型（0000011）读、S 型（0100011）写。
// 一条指令不可能同时读写内存，所以这两个信号不会同时为真；
// 读到的数据在 MemoryAccess 阶段按 funct3 做字节选择与符号/零扩展。
// 写法说明：(opcode === 大类) 本身就是布尔结果，可直接赋给 Bool 输出，
// 不需要再套 Mux；括号只是让阅读更清楚。硬件上就是一个 7 位比较器。
io.memory_read_enable:= (opcode === InstructionTypes.L) // 读内存使能：是 L 型 load（opcode=0000011）时为真，其余指令为假；送访存模块决定是否整理读回数据
io.memory_write_enable:= (opcode === InstructionTypes.S) // 写内存使能：是 S 型 store（opcode=0100011）时为真，其余指令为假；送访存模块决定是否产生写信号


// 写回数据来源是三选一，用嵌套 Mux 按优先级判断：先看是不是 load，
// 再看是不是 jal/jalr，最后默认 ALU 结果。
// NextInstructionAddress 是 PC + 4（返回地址），由 WriteBack 模块根据
// instruction_address 算出；load 的结果只能来自内存，ALU 在这里只算了地址。
// 嵌套 Mux 的读法：外层条件成立选第一个值，否则看内层 Mux 的结果；
// 硬件上等价于一个三选一多路选择器，编码 0/1/3 见 RegWriteSource 表。
io.wb_reg_write_source:= Mux( // 写回来源三选一（外层 Mux）：输出 2 位编码送写回模块
opcode === InstructionTypes.L, // 外层条件：当前指令是否属于加载指令（L 型，opcode=0000011）
RegWriteSource.Memory, // 条件为真输出编码 01：写回内存读出的数据（load 的结果在内存里，ALU 只算了地址）
Mux( // 外层条件为假时看内层 Mux：在跳转返回地址与 ALU 结果之间二选一
opcode === Instructions.jal || opcode === Instructions.jalr, // 内层条件：是 jal（1101111）或 jalr（1100111）吗
RegWriteSource.NextInstructionAddress, // 内层为真输出编码 11：写回 PC+4 作为返回地址，存入 rd（通常是 ra 寄存器）
RegWriteSource.ALUResult // 内层为假输出编码 00：写回 ALU 结果，覆盖 add/addi/lui/auipc 等全部运算指令；sw/beq 也落到这里但它们不写寄存器，无害
) // 内层 Mux 结束
) // 外层 Mux 结束：wb_reg_write_source 赋值完毕
/*
| 条件 | 写回来源 |
| 加载类 L | 内存读取数据 |
| jal 或 jalr | 当前 PC + 4 |
| 其他情况 | ALU 结果 |
*/



// lab1(InstructionDecode) end（补全部分到此结束，下面两个信号是框架给好的）



// 是否写寄存器（框架给好）：把所有“有 rd 且要保存结果”的指令大类
// 用 || 列出来——R 型、I 型、L 型、auipc、lui、jal、jalr 共七类。
// 不在名单里的 S 型（写内存）、B 型（只决定跳转）、fence、CSR 等
// 一律不写。注意写 rd=x0 的指令（如 NOP）这里仍为真，但寄存器堆
// 内部会拦截对 x0 的写入，所以 x0 恒为 0 不受影响。
// 表达式跨两行书写，行尾的 || 表示下一行继续，硬件上是七个比较器
// 的结果做或运算。
io.reg_write_enable:= (opcode === InstructionTypes.RM) || (opcode === InstructionTypes.I) || // 写使能条件前半：是 R 型（0110011）或 I 型立即数运算（0010011）则写寄存器
(opcode === InstructionTypes.L) || (opcode === Instructions.auipc) || (opcode === Instructions.lui) || // 条件中段：是 L 型 load（0000011）或 auipc（0010111）或 lui（0110111）则写寄存器
(opcode === Instructions.jal) || (opcode === Instructions.jalr) // 条件后半：是 jal（1101111）或 jalr（1100111）则写寄存器（保存返回地址）；七类任一成立写使能为真

/*
最后两项：是否写寄存器、写哪里
| 指令 | 是否写通用寄存器 | 原因 |
| add、addi | 是 | 保存计算结果 |
| lw | 是 | 保存内存读取的数据 |
| lui、auipc | 是 | 保存构造或计算结果 |
| jal、jalr | 是 | 保存返回地址 |
| sw | 否 | 写的是内存 |
| beq | 否 | 控制是否跳转 |
*/
io.reg_write_address:= io.instruction(11, 7) // 把 rd 字段 [11:7] 作为目标寄存器编号输出（5 位）；不写寄存器的指令此位置可能是立即数的一部分，但写使能为假时不会真的写，无害；注：这里直接切片而未用上面定义的 rd 变量，两者等价





/*
总的表为

| 指令示例 | ALU 第二个输入 | 读内存 | 写内存 | 写回来源 | 写寄存器 |
| add x3,x1,x2 | 寄存器 | 否 | 否 | ALU | 是 |
| addi x3,x1,5 | 立即数 | 否 | 否 | ALU | 是 |
| lw x3,8(x1) | 立即数 | 是 | 否 | 内存 | 是 |
| sw x3,8(x1) | 立即数 | 否 | 是 | 不使用 | 否 |
| beq x1,x2,offset | 立即数 | 否 | 否 | 不使用 | 否 |
| jal x1,offset | 立即数 | 否 | 否 | PC + 4 | 是 |
| jalr x1,8(x2) | 立即数 | 否 | 否 | PC + 4 | 是 |
*/
} // InstructionDecode 模块定义结束
