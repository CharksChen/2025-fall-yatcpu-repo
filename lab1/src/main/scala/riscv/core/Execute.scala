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
文件头 · Execute.scala（执行阶段 EX，单周期 CPU 的第三阶段）
================================================================================

译码阶段（InstructionDecode）只做“决策”：这条指令是什么、操作数从哪来、
要不要访存、结果写回哪。执行阶段做“干活”：把两个操作数真正送进 ALU 算出
结果，同时判断这条指令要不要跳转、跳到哪个地址。本模块内部包含两个子模块：
ALUControl（查表决定做哪种运算）和 ALU（真正做加减移位逻辑运算的电路）。
本模块本身没有寄存器（没有 RegInit），是纯组合逻辑：输入一变，输出立刻
跟着变，同一个时钟周期内就能把结果交给访存、写回和取指模块。这正是
“单周期”能成立的原因之一——一条指令在一个周期内流过全部五个阶段。


instruction 当前这条 32 位机器指令的原文（用来切 opcode/funct3/funct7）。
instruction_address 当前指令的地址，也就是 PC（程序计数器）的值，32 位。
reg1_data 源寄存器 rs1 里读出来的 32 位值（来自寄存器堆）。
reg2_data 源寄存器 rs2 里读出来的 32 位值（来自寄存器堆）。
immediate 译码阶段已经提取并符号扩展好的 32 位立即数。
aluop1_source 1 位选择信号：ALU 第一个操作数选寄存器还是选 PC。
aluop2_source 1 位选择信号：ALU 第二个操作数选寄存器还是选立即数。


mem_alu_result ALU 的 32 位运算结果。名字里的 mem 是因为它首先要送给
访存阶段当访存地址用（load/store 的地址就是它），同时
在 CPU.scala 里它也被送给写回阶段当普通运算结果用。
if_jump_flag 1 位：这条指令执行完要不要跳走（给取指模块 IF 用）。
if_jump_address 32 位：如果要跳，跳到哪个地址（给取指模块 IF 用）。


上游：instruction 和 instruction_address 来自取指模块 InstructionFetch；
reg1_data/reg2_data 来自寄存器堆 RegisterFile 的两个读端口；
immediate 和两个 source 选择信号来自译码模块 InstructionDecode。
下游：mem_alu_result 送访存模块 MemoryAccess（当地址）和写回模块
WriteBack（当运算结果）；if_jump_flag / if_jump_address 送回取指
模块，决定下一拍 PC 是顺序 +4 还是跳到目标地址。注意这条“反馈线”
在单周期设计里是组合逻辑，同一周期内生效，不用多等一拍。


Q1：Execute 里为什么要再切一遍 opcode/funct3/funct7，译码不是切过了吗？
A1：译码切字段是为了产生控制信号，执行切字段是为了喂给 ALUControl 决定
做哪种运算、以及判断分支条件；两个模块各切各的，互不依赖，硬件上
切字段只是接线（选哪几根线），几乎不花成本。
Q2：ALU 结果和跳转目标地址有什么区别？为什么不直接拿 ALU 结果当跳转地址？
A2：对 jal/B 型两者数值相同（都是 PC+立即数），但 jalr 的跳转目标是
rs1+立即数，而 ALU 在 jalr 时算的也是这个值；本设计另用一个加法器
单独算跳转地址，使“是否跳转/跳到哪”这条反馈路径不依赖 ALU 的功能
选择，逻辑更直白，代价是多一个加法器（面积换清晰）。
Q3：分支比较为什么不用 ALU 做减法看符号，而是在这里直接比较两个寄存器？
A3：直接用 ===、<、>= 等比较运算符生成布尔值最直观，且有符号/无符号
只需 asSInt/asUInt 切换解释方式；用 ALU 减法还要处理溢出对符号位的
影响，反而容易错。
Q4：if_jump_flag 里 && 和 || 谁先算？会不会把 jal 也误判？
A4：Scala 里 && 优先级高于 ||，所以表达式等价于
jal || jalr || (是 B 型 && 分支条件成立)，jal/jalr 无条件跳转，
B 型必须条件成立才跳，不会误判。

思考顺序：拿到哪些数据 → 选择 ALU 输入 → 决定执行什么运算 → 输出结果并判断跳转
刚学过的译码模块决定“选哪一路”；现在执行模块根据这些控制信号，真正把数据送进运算电路
================================================================================
*/


package riscv.core // 包名：本文件属于 riscv.core 包，与其他核心模块同包，可直接互相引用类名

import chisel3._ // 导入 Chisel 核心：Module、IO、Bundle、Input/Output、UInt、Bool、Mux、:= 等都在这里
import chisel3.util.{Cat, MuxLookup} // 只导入 util 里的 Cat（拼接位）和 MuxLookup（按 key 查表选择）；注：本文件实际只用到了 MuxLookup，Cat 并未使用（无害的冗余导入）
import riscv.Parameters // 导入全局参数对象：DataWidth=32.W、AddrWidth=32.W、InstructionWidth=32.W 等位宽常量

class Execute extends Module { // 定义硬件模块 Execute；extends Module 表示它是一个可综合的硬件模块，Chisel 会为它生成电路
val io = IO(new Bundle { // io 是本模块对外的全部端口集合；IO(...) 把这个 Bundle 声明为模块接口，Bundle 相当于把一束信号打包
val instruction = Input(UInt(Parameters.InstructionWidth)) // 输入：当前机器指令，32 位无符号数（InstructionWidth = 32.W）
val instruction_address = Input(UInt(Parameters.AddrWidth)) // 输入：当前机器指令的地址，即 PC，32 位（AddrWidth = 32.W）
val reg1_data = Input(UInt(Parameters.DataWidth)) // 输入：源寄存器 rs1 读出的值，32 位数据（DataWidth = 32.W）
val reg2_data = Input(UInt(Parameters.DataWidth)) // 输入：源寄存器 rs2 读出的值，32 位数据
val immediate = Input(UInt(Parameters.DataWidth)) // 输入：译码阶段提取并扩展好的立即数，32 位
val aluop1_source = Input(UInt(1.W)) // 输入：ALU 操作数 1 的来源选择信号，1 位；0=来自寄存器 1，1=来自指令地址（PC），编码见 InstructionDecode.scala 里的 ALUOp1Source
val aluop2_source = Input(UInt(1.W)) // 输入：ALU 操作数 2 的来源选择信号，1 位；0=来自寄存器 2，1=来自立即数，编码见 ALUOp2Source

val mem_alu_result = Output(UInt(Parameters.DataWidth)) // 输出：ALU 运算结果，32 位，供访存模块 MemoryAccess 当访存地址、也供写回模块当运算结果
// 注意：下面两个信号是给取指模块（InstructionFetch）用的——在 CPU.scala 里
// 接到 inst_fetch.io.jump_flag_id / jump_address_id，取指模块据此决定下一拍 PC。
// 命名里的 if 前缀就是 InstructionFetch 的缩写，表示“送往取指阶段”，
// 不是英文单词 if；同理 mem_ 前缀表示“送往访存阶段”。
val if_jump_flag = Output(Bool()) // 输出：是否跳转的标志，1 位布尔，供取指模块使用；true=下一拍 PC 跳到 if_jump_address，false=顺序 PC+4
val if_jump_address = Output(UInt(Parameters.DataWidth)) // 输出：跳转目标地址，32 位，供取指模块使用；只有 if_jump_flag 为 true 时才被采用
}) // Bundle 定义结束，io 端口声明完毕；注意输入输出方向都是站在本模块角度说的

// 下面五行是“切字段”：从 32 位指令里按 RISC-V 固定位置截取各字段。
// Chisel 语法 io.instruction(高位, 低位) 表示取闭区间 [高位:低位] 的位段，
// 这在硬件上只是挑出对应的那几根线重新命名，不产生任何逻辑门。
// RISC-V 指令字段布局（所有格式共用同一位置，这是 RISC-V 设计的精髓，
// 译码器不用先判断格式就能先把寄存器编号送去读寄存器堆）：
// [31:25] funct7 [24:20] rs2 [19:15] rs1
// [14:12] funct3 [11:7] rd [6:0] opcode
val opcode = io.instruction(6, 0) // 取最低 7 位 opcode：决定指令大类（如 0110011=R 型运算、1100011=B 型分支、1101111=jal、1100111=jalr）
val funct3 = io.instruction(14, 12) // 取 3 位 funct3：在同一 opcode 内再细分具体指令（如 B 型里 000=beq、001=bne、100=blt）
val funct7 = io.instruction(31, 25) // 取最高 7 位 funct7：R 型里区分 add/sub（bit30 即 funct7 的第 5 位）、srl/sra 等
val rd = io.instruction(11, 7) // 取 5 位 rd：目的寄存器编号；注：lab1 的 Execute 并不使用 rd（写回地址由译码模块输出），这里切出来是为后续 lab 的 CSR 指令预留，属未使用信号
val uimm = io.instruction(19, 15) // 取 5 位 uimm：CSR 立即数指令（csrrwi 等）用的 5 位无符号立即数，位置恰好与 rs1 字段重合；lab1 未使用，为 lab2 预留

val alu = Module(new ALU) // 实例化 ALU 子模块：根据操作类型 func 和两个输入 op1/op2，算出结果 result；Module(...) 是 Chisel 里例化子模块的写法
val alu_ctrl = Module(new ALUControl) // 实例化 ALU 控制子模块：根据指令的 opcode、funct3、funct7 查表，决定 ALU 要执行的具体运算类型

alu_ctrl.io.opcode:= opcode // 把切出的 opcode（7 位）送进 ALUControl；:= 是 Chisel 的硬件连接/赋值运算符，方向是右边驱动左边
alu_ctrl.io.funct3:= funct3 // 把 funct3（3 位）送进 ALUControl，用于在同一 opcode 内选具体运算
alu_ctrl.io.funct7:= funct7 // 把 funct7（7 位）送进 ALUControl，用于区分 add/sub、srl/sra（看它的 bit5，即指令 bit30）

// ==========================================================================
// lab1(Execute)：三根 ALU 输入线的连接
// --------------------------------------------------------------------------
// 补全内容一共三行：alu.io.func、alu.io.op1、alu.io.op2。
// 一句话总括：ALU 本身是个“只会算、不动脑”的部件，它有三个输入——
// func 决定做哪种运算（加/减/移位/逻辑……），op1、op2 是两个操作数。
// Execute 要做的就是把这三根线接到正确的来源：
// func ← ALUControl 查表的结果（它看了 opcode/funct3/funct7）；
// op1 ← 在“寄存器 1 的值”和“PC”之间二选一，选择信号 aluop1_source
// 来自译码模块；
// op2 ← 在“寄存器 2 的值”和“立即数”之间二选一，选择信号
// aluop2_source 来自译码模块。
// 硬件上 op1/op2 的二选一就是两个 32 位宽的二选一多路选择器（Mux）。
//
//
// 追问 1：为什么 op1 有时候要选 PC？哪些指令？
// 答：auipc、jal、B 型分支这三类要算“PC + 立即数”：auipc 的结果是
// PC 加上高位立即数，jal 和分支的跳转目标是 PC 加偏移量。所以译码
// 阶段把 aluop1_source 置 1（InstructionAddress），这里就把 PC 送进
// ALU 当第一个加数。其余指令（add、addi、lw、sw、jalr 等）的第一个
// 操作数都是 rs1 寄存器的值，aluop1_source 为 0。
// 追问 2：为什么 op2 只有 R 型选寄存器？
// 答：只有 R 型（如 add x3, x1, x2）两个操作数都来自寄存器；I 型
// （addi）、L 型（lw 算地址 rs1+偏移）、S 型（sw 算地址）、B 型和
// jal（算目标 PC+偏移）、lui/auipc 的第二个操作数都是立即数。所以
// 译码的规则是 opcode 为 RM（0110011）时选寄存器、否则选立即数。
// 追问 3：lui 的 op1 选的是什么？结果为什么对？
// 答：lui 的 aluop1_source 是 0（选寄存器），但译码模块把 rs1 读地址
// 强制改成了 0 号寄存器，而 x0 恒为 0，于是 ALU 算 0 + 立即数（立即数
// 已是 imm 左移 12 位），结果正好是 lui 要写入 rd 的值。这是借用现有
// 通路的小技巧，不用为 lui 单独加一条直通线。
// 追问 4：Mux 的三个参数顺序是什么？写反会怎样？
// 答：Mux(条件, 条件为真时的值, 条件为假时的值)。写反就会在该选 PC
// 时选寄存器、该选立即数时选寄存器，跳转目标和访存地址全错，程序
// 直接跑飞，单元测试也过不了。
// 追问 5：func 为什么不由译码模块直接产生，非要 Execute 里再放一个
// ALUControl？
// 答：这是框架给定的划分：译码产生“数据通路选择”类控制信号（操作数
// 来源、访存使能、写回来源），ALUControl 专门负责“运算类型”这一张
// 查表逻辑，放在 Execute 内部与 ALU 就近连接。功能上放哪都行，这样
// 分模块职责更单一，也方便单独测试。
// ==========================================================================

// 补充部分很明显就是补做什么运算、操作数 1、操作数 2

// ALU 本身不知道做什么运算，它只算 func(op1, op2)；“做什么运算”由 ALUControl
// 根据 opcode / funct3 / funct7 查表决定，Execute 只负责把这个结果转接给 ALU。
// 如果这里接错，ALU 就会算错（例如该做 sub 却做了 add）。
// func 的类型是 ALUFunctions 枚举（zero/add/sub/sll/slt/xor/or/and/srl/sra/sltu），
// 不是普通整数，所以只能从 ALUControl 的输出接，不能自己随便填一个数。
alu.io.func:= alu_ctrl.io.alu_funct // ALUControl 的输出 → ALU 的 func 输入：告诉 ALU 这次做哪种运算

// Mux(条件, 真值, 假值) 是 Chisel 的二选一多路选择器，条件是 1 位布尔。
// 这里把 1 位的 aluop1_source 与常量 ALUOp1Source.InstructionAddress（=1）
// 做 === 比较得到布尔条件；=== 是硬件相等比较（生成比较电路），不要和
// Scala 的 == 混淆——== 是在生成电路的“元程序”里比较两个 Scala 对象，
// 用在硬件信号上得不到想要的电路。
alu.io.op1:= Mux( // 根据 aluop1_source 选择 ALU 的第一个操作数（32 位二选一）
io.aluop1_source === ALUOp1Source.InstructionAddress, // 条件：选择信号等于 1（InstructionAddress）吗？注意这里比较的是译码给的编码，不是直接拿信号当布尔用
io.instruction_address, // 条件为真选 PC：auipc / jal / B 型要算 PC + 立即数（auipc 的结果、或跳转目标地址）
io.reg1_data // 条件为假选寄存器 1 的值：其余指令（add/addi/lw/sw/jalr/lui 等）的操作数 1 来自寄存器堆，lui 时读的是 x0=0
) // Mux 结束：op1 的来源二选一完成
alu.io.op2:= Mux(io.aluop2_source === ALUOp2Source.Immediate, // 根据 aluop2_source 选择 ALU 的第二个操作数；条件为选择信号等于 1（Immediate）
io.immediate, // 条件为真选立即数：除 R 型外的所有指令（I / L / S / B / J 型及 lui/auipc）
io.reg2_data // 条件为假选寄存器 2 的值：只有 R 型（opcode=0110011）两个操作数都在寄存器里
) // Mux 结束：op2 的来源二选一完成

// lab1(Execute) end（补全部分到此结束，下面是框架给好的跳转判断逻辑）

io.mem_alu_result:= alu.io.result // ALU 的输出 → Execute 的输出 mem_alu_result：同一结果既给访存当地址、也给写回当运算结果，在 CPU.scala 里分两路接出

/*
是否跳转 =
是 jal
或者是 jalr
或者（是条件分支，并且分支条件成立）

细节说明：
- jal（opcode 1101111）和 jalr（opcode 1100111）是无条件跳转，只要是
这两条指令就必然跳，所以直接看 opcode 即可，不需要任何条件。
- B 型分支（opcode 1100011）是条件跳转：先确认是 B 型，再用 funct3
查表看具体是哪条分支指令、对应的比较条件是否成立。
- 分支比较的对象是两个源寄存器的值 reg1_data 与 reg2_data（注意不是
ALU 的 op1/op2：B 型时 op1 选的是 PC、op2 选的是立即数，那是用来
算跳转目标的；比较必须用寄存器原值，所以这里直接用 reg1/reg2）。
- 有符号比较（blt/bge）用 asSInt 把 32 位位模式按补码解释；无符号
比较（bltu/bgeu）用 asUInt 按无符号解释。同一串比特，解释方式不同，
比较结果可能不同，这正是 blt 与 bltu 的区别。asSInt/asUInt 只改变
“怎么解释”，不改变比特本身，也不生成额外电路（比较器内部处理符号）。
- MuxLookup(键, 默认值, 键值对表)：拿 funct3 去表里匹配，匹配上就输出
对应的布尔表达式结果；都匹配不上输出默认值 false.B（不跳转），这是
安全兜底——遇到未定义的 funct3 编码宁可不跳。
- false.B 是 Chisel 的布尔常量 false；.B 是把 Scala 布尔转成硬件布尔的后缀。
- 运算符优先级：Scala 中 && 高于 ||，所以整式等价于
jal || jalr || (B型 && 条件成立)，括号只加在 B 型判断上也足够。
*/
io.if_jump_flag:= opcode === Instructions.jal || // 条件一：是 jal 指令（opcode=1101111）则无条件跳转；Instructions.jal 是译码文件里定义的 opcode 常量
(opcode === Instructions.jalr) || // 条件二：是 jalr 指令（opcode=1100111）则无条件跳转；括号只是让阅读更清楚
(opcode === InstructionTypes.B) && MuxLookup( // 条件三（前半）：是 B 型分支（opcode=1100011），并且（&& 后半）分支条件成立；&& 优先级高于 ||，所以不会把 jal/jalr 卷进来
funct3, // MuxLookup 的键：用 funct3（3 位）区分六条分支指令
false.B, // MuxLookup 的默认值：funct3 不在下表里（未定义编码）时条件为假，即不跳转
IndexedSeq( // MuxLookup 的键值对表开始：每一项是 funct3 编码 -> 对应的比较条件（布尔）
InstructionsTypeB.beq -> (io.reg1_data === io.reg2_data), // beq（funct3=000）：两寄存器值相等则跳；=== 是硬件相等比较，输出布尔
InstructionsTypeB.bne -> (io.reg1_data =/= io.reg2_data), // bne（funct3=001）：两值不相等则跳；=/= 是 Chisel 的硬件不相等比较（Scala 里没有这个运算符）
InstructionsTypeB.blt -> (io.reg1_data.asSInt < io.reg2_data.asSInt), // blt（funct3=100）：有符号小于则跳；asSInt 把位模式按补码有符号数解释后再比较
InstructionsTypeB.bge -> (io.reg1_data.asSInt >= io.reg2_data.asSInt), // bge（funct3=101）：有符号大于等于则跳
InstructionsTypeB.bltu -> (io.reg1_data.asUInt < io.reg2_data.asUInt), // bltu（funct3=110）：无符号小于则跳；asUInt 按无符号解释（reg 数据本就是 UInt，这里写明意图）
InstructionsTypeB.bgeu -> (io.reg1_data.asUInt >= io.reg2_data.asUInt) // bgeu（funct3=111）：无符号大于等于则跳；注：funct3=010、011 在 RISC-V 里未定义，会落到默认值 false 不跳

/*
| 分支指令 | 跳转条件 |
| `beq` | 两个值相等 |
| `bne` | 两个值不等 |
| `blt` | 第一个值小于第二个，按有符号解释 |
| `bge` | 第一个值大于等于第二个，按有符号解释 |
| `bltu` | 第一个值小于第二个，按无符号解释 |
| `bgeu` | 第一个值大于等于第二个，按无符号解释 |
*/
) // IndexedSeq 键值对表结束
) // MuxLookup 结束，同时整个 if_jump_flag 表达式结束：三条件任一为真就跳转

// 跳转目标地址的计算（与上面的“是否跳转”配套）：
// - jalr：目标 = rs1 的值 + 立即数（寄存器间接跳转，基址在寄存器里）；
// - jal 和 B 型：目标 = PC + 立即数（PC 相对跳转，偏移量相对当前指令）。
// 这里用一个独立的加法器（io.immediate + Mux(...)）算目标，而不是复用
// ALU 的结果。数值上对 jal/B 型/jalr 三者 ALU 结果恰好也等于目标地址
// （因为 ALUControl 对这三类都选 add、操作数选择也正好凑成同样的两个
// 加数），但单独算使跳转反馈路径与 ALU 功能选择解耦，读代码时一眼能
// 看出目标地址的来历；代价是多一个 32 位加法器的面积。
// 注意一个与 RISC-V 规范的差异（代码现状，注释如实说明）：规范要求
// jalr 的目标地址把最低位清零（& ~1，保证偶数地址），本代码没有做
// 这个掩码，直接用 rs1+立即数。正常编译器生成的 jalr 目标本来就是
// 4 字节对齐的，所以实际程序不受影响，但若老师问起要能指出这一点。
// 另外：非跳转指令时这个输出也会算出一个数（PC+立即数），但因为
// if_jump_flag 为假，取指模块不会采用它，所以无害——组合逻辑里
// “算了但不用”是常态，不必为此加使能。
io.if_jump_address:= io.immediate + Mux(opcode === Instructions.jalr, io.reg1_data, io.instruction_address) // 跳转地址 = 立即数 + （jalr 时选 rs1 的值，否则选 PC）；Mux 在这里做加数二选一，外层 + 是 32 位加法器，结果溢出按 32 位截断（地址回绕，符合硬件行为）
} // Execute 模块定义结束
