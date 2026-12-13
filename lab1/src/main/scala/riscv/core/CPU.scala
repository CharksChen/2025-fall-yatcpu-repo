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
文件头 · CPU.scala（单周期 CPU 顶层：只负责实例化六个子模块并把它们连起来）
================================================================================

本文件不实现任何运算逻辑，它是“接线板”：把寄存器堆、取指、译码、执行、
访存、写回六个子模块各实例化一个，再用:= 把它们的端口按数据通路图
一根一根连起来，并把需要与外界（内存/外设）打交道的信号接到 CPU 的
对外接口 CPUBundle 上。理解本文件等于理解整个单周期 CPU 的数据通路：
一条指令在一个时钟周期内，信号从取指出发，流经译码、执行、访存、写回，
最后写回寄存器堆；同时执行阶段算出的跳转信号反馈回取指，决定下一拍 PC。
整个 CPU 里真正的时序状态只有两处：取指模块里的 PC 寄存器和寄存器堆里
的 32 个通用寄存器（以及片外内存）；其余全是组合逻辑，所以一个周期内
信号能从头流到尾，这就是“单周期”的含义。


instruction_address 输出：当前 PC，告诉外界“我要这条地址的指令”。
instruction 输入：外界按 PC 读回的 32 位指令字。
instruction_valid 输入：外界告诉 CPU“这条指令数据有效了”，无效时 PC 不动。
memory_bundle 与数据内存/外设的接口束（地址、写数据、写使能、
字节写掩码、读数据），方向经 Flipped 翻转，详见下。
deviceSelect 输出：访存地址最高 3 位译出的“选哪个外设”编号，
外界据此把访存请求路由到内存或某个外设（MMIO）。
debug_read_address 输入：调试时想偷看哪个通用寄存器（编号）。
debug_read_data 输出：那个寄存器的值，供测试平台检查运行结果。


取指 inst_fetch：输出指令与 PC；接收执行阶段的跳转反馈和外界的指令数据。
译码 id：接收指令，输出寄存器读地址、立即数和全部控制信号。
寄存器堆 regs：按译码给的地址读出两个源操作数；周期末按写回数据写入。
执行 ex：接收指令、PC、两个源操作数、立即数和选择信号；输出 ALU 结果
与跳转信号。
访存 mem：接收 ALU 结果（地址）、rs2 的值（待写数据）和访存使能，
与外界内存交换数据，输出 load 读到的数据。
写回 wb：三选一（ALU 结果 / 内存数据 / PC+4）选出要写回寄存器的值。


Q1：CPU.scala 里为什么没有任何 when 和寄存器？逻辑都去哪了？
A1：顶层只做结构连接（structural），行为逻辑都在各子模块里；状态只有
PC 和寄存器堆，分别封装在取指和寄存器堆模块内部。
Q2：deviceSelect 和地址高位清零是怎么回事？为什么访存地址要改？
A2：地址最高 3 位（addr[31:29]）用来选 8 个从设备之一（内存或外设，
这就是内存映射 I/O 的地址译码）；选完之后把这 3 位清零再发给设备，
让每个设备只看到自己窗口内的偏移地址，不必关心自己被映射在哪段。
Q3：一条 lw 指令的信号在本文件里依次经过哪些连线？
A3：取指输出指令 → 译码输出 rs1 读地址与立即数 → 寄存器堆读出基址 →
执行算出地址（基址+偏移）→ 访存拿地址去读内存 → 写回选内存数据 →
写进寄存器堆的 rd；同时跳转标志为假，下一拍 PC 顺序 +4。
Q4：漏接一根线会怎样？
A4：Chisel 里模块输入端口悬空（没有驱动）在生成电路时会报错，所以
补全的七根线漏任何一根都编译不过，这也是检查连线完整性的天然手段。
================================================================================
*/

package riscv.core // 包名：与各核心子模块同属 riscv.core 包，所以下面能直接用类名实例化它们

import chisel3._ // 导入 Chisel 核心：Module、IO、:= 连接运算符等
import chisel3.util.Cat // 只导入 Cat：把几段位拼接成一个更宽的数，本文件用来拼访存地址（高位补 0）
import riscv.{CPUBundle, Parameters} // 导入 CPU 对外接口定义 CPUBundle 和全局参数 Parameters（位宽、设备数等常量）

class CPU extends Module { // 定义顶层模块 CPU；它本身也是一个硬件模块，对外呈现 CPUBundle 接口
val io = IO(new CPUBundle) // io 是 CPU 对外端口：指令地址/数据、访存接口束、设备选择、调试口，定义见 CPUBundle.scala；注意 CPUBundle 里的 memory_bundle 已用 Flipped 翻转方向，站在 CPU 角度 address/write_* 是输出、read_data 是输入

val regs = Module(new RegisterFile) // 实例化寄存器堆模块：保存 32 个通用寄存器（x0 恒为 0），提供两个读端口、一个写端口和一个调试读端口
val inst_fetch = Module(new InstructionFetch) // 实例化取指模块：内含 PC 寄存器，输出当前指令与 PC，接收跳转反馈决定下一拍 PC
val id = Module(new InstructionDecode) // 实例化译码模块：解析指令字段、提取立即数、生成全部控制信号（纯组合逻辑）
val ex = Module(new Execute) // 实例化执行模块：内含 ALU 与 ALUControl，做运算并判断是否跳转（纯组合逻辑）
val mem = Module(new MemoryAccess) // 实例化访存模块：处理 load/store 的字节选择、扩展与写掩码，与外界内存接口对接（纯组合逻辑）
val wb = Module(new WriteBack) // 实例化写回模块：一个三选一多路选择器，选出最终写回寄存器的数据（纯组合逻辑）


// deviceSelect 取访存地址的最高 3 位：Parameters.AddrBits=32，
// SlaveDeviceCount=8 个从设备，SlaveDeviceCountBits=log2Up(8)=3，
// 所以切片是 address(31, 29)。这就是 MMIO 地址译码：程序用普通
// load/store 指令访问不同地址段，硬件靠最高 3 位把请求路由到内存
// 或不同外设（如 UART、显示等），每个设备占 2 的 29 次方字节的窗口。
// 注意这里取的是访存模块内部的完整地址 mem.io.memory_bundle.address
// （即 ALU 算出的原始地址），不是下面清零高位之后发出去的地址。
io.deviceSelect:= mem.io.memory_bundle.address(Parameters.AddrBits - 1, Parameters.AddrBits - Parameters.SlaveDeviceCountBits) // 输出设备选择编号（3 位）：等于访存地址的最高 3 位 addr[31:29]，外界据此选中内存或某个外设

inst_fetch.io.jump_address_id:= ex.io.if_jump_address // 跳转目标地址反馈：执行模块算出“跳到哪里”，送回取指模块；若跳转标志为真，下一拍 PC 就等于这个地址
inst_fetch.io.jump_flag_id:= ex.io.if_jump_flag // 跳转标志反馈：与上一行成对，执行模块算出“是否跳转”，送回取指模块决定 PC 下一拍是跳走还是顺序 +4
inst_fetch.io.instruction_valid:= io.instruction_valid // 把外界的“指令有效”信号转交取指模块：有效时才更新 PC 并输出指令，无效时 PC 保持、输出 NOP 兜底
inst_fetch.io.instruction_read_data:= io.instruction // 把外界按 PC 读回的 32 位指令字转交取指模块，作为当前指令的来源
io.instruction_address:= inst_fetch.io.instruction_address // 把取指模块的 PC 输出到 CPU 外界：外界内存按这个地址读指令再从 io.instruction 送回来，形成取指闭环

regs.io.write_enable:= id.io.reg_write_enable // 寄存器写使能：由译码模块根据 opcode 决定这条指令要不要写通用寄存器（如 sw/beq 不写，add/lw/jal 写）
regs.io.write_address:= id.io.reg_write_address // 寄存器写地址：译码模块从指令 rd 字段 [11:7] 切出的目的寄存器编号（5 位，0 到 31）
regs.io.write_data:= wb.io.regs_write_data // 寄存器写数据：写回模块三选一选出的 32 位值（ALU 结果 / 内存读数据 / PC+4）；写发生在时钟沿，下一周期才读得到新值
regs.io.read_address1:= id.io.regs_reg1_read_address // 寄存器读地址 1：译码模块给出的 rs1 编号（lui 时被强制为 0，借 x0=0 算 0+立即数）
regs.io.read_address2:= id.io.regs_reg2_read_address // 寄存器读地址 2：译码模块给出的 rs2 编号；不需要 rs2 的指令读出的值会被忽略，无害

regs.io.debug_read_address:= io.debug_read_address // 调试读地址直通：外界（测试平台）指定想查看的寄存器编号，转交寄存器堆的调试读端口
io.debug_read_data:= regs.io.debug_read_data // 调试读数据直通：把寄存器堆调试端口读出的值输出到外界，用于验收时检查程序运行结果（如斐波那契算出的 55）

id.io.instruction:= inst_fetch.io.instruction // 把当前指令送进译码模块：译码据此切字段、提立即数、产生全部控制信号；这是数据通路主线的第一步

// ==========================================================================
// lab1(cpu)：Execute 模块七个输入的连线
// --------------------------------------------------------------------------
// 以下 7 根线是 lab1 要求补全的连线：把 Execute 模块的 7 个输入接到
// 正确的来源。补完后 Execute 的每个输入都有了驱动——Chisel 里输入悬空
// 编译会报错，所以漏接任何一根线都过不了编译。
// 记忆方法：按数据通路图分三组——
// 第一组（指令与 PC）来自取指模块 inst_fetch；
// 第二组（两个源操作数）来自寄存器堆 regs；
// 第三组（立即数与两个选择信号）来自译码模块 id。
// 写每一行时左边是“谁的哪个输入”，右边是“谁的哪个输出”，:= 表示
// 右边驱动左边；方向写反（拿输入驱动输出）Chisel 会直接报错。
//
//
// 追问 1：为什么 Execute 还需要原始指令？译码不是已经处理过了吗？
// 答：Execute 内部的 ALUControl 要看 opcode/funct3/funct7 决定做哪种
// 运算，分支判断也要看 opcode/funct3。译码产生的控制信号里不包含
// “做哪种运算”这一项，所以指令原文必须再送一份给 Execute。
// 追问 2：reg1_data 和 reg2_data 为什么不经译码转手？
// 答：译码只负责给出“读哪个寄存器”的编号（地址），真正的数据由
// 寄存器堆读出后直接送执行模块；译码模块的端口里根本没有数据通道，
// 这是控制通路与数据通路分离的典型划分。
// 追问 3：immediate 为什么来自译码而不是 Execute 自己提取？
// 答：立即数的提取方式随指令格式变化（I/S/B/J/U 各不同），这属于
// 译码的职责；Execute 只拿到扩展好的 32 位立即数直接使用，职责单一。
// 追问 4：aluop1_source/aluop2_source 是几位？分别控制什么？
// 答：各 1 位。aluop1_source 控制 ALU 第一个操作数选 rs1 的值（0）
// 还是 PC（1，auipc/jal/分支用）；aluop2_source 控制第二个操作数选
// rs2 的值（0，仅 R 型）还是立即数（1，其余格式）。
// 追问 5：这七根线里哪根接错最难发现？
// 答：reg1_data 与 reg2_data 接反时加法等交换运算看不出问题，但减法、
// 比较、访存基址会出错；instruction_address 若误接成别的地址，
// auipc 和跳转目标会整体偏移。这类错误靠单元测试的定向用例抓。
// ==========================================================================

/*
| 执行模块输入 | 需要什么 | 谁能提供 |
| `instruction` | 当前指令，供 ALU 控制和分支判断使用 | 取指模块 |
| `instruction_address` | 当前 PC，供地址计算使用 | 取指模块 |
| `reg1_data` | 第一个源寄存器中的值 | 寄存器堆 |
| `reg2_data` | 第二个源寄存器中的值 | 寄存器堆 |
| `immediate` | 提取并扩展后的立即数 | 译码模块 |
| `aluop1_source` | ALU 第一个输入选什么 | 译码模块 |
| `aluop2_source` | ALU 第二个输入选什么 | 译码模块 |
*/
ex.io.instruction:= inst_fetch.io.instruction // 执行模块接收取指模块的当前机器指令（32 位原文），供内部 ALUControl 查表和分支判断切字段使用
ex.io.instruction_address:= inst_fetch.io.instruction_address // 执行模块接收取指模块的当前 PC（32 位），供 auipc 算 PC+立即数、jal/分支算跳转目标使用
ex.io.reg1_data:= regs.io.read_data1 // 执行模块接收寄存器堆读端口 1 的值，即 rs1 寄存器的内容（32 位），是 ALU 操作数 1 的候选、也是 jalr 跳转基址和分支比较的左操作数
ex.io.reg2_data:= regs.io.read_data2 // 执行模块接收寄存器堆读端口 2 的值，即 rs2 寄存器的内容（32 位），是 ALU 操作数 2 的候选（R 型时选用）和分支比较的右操作数
ex.io.immediate:= id.io.ex_immediate // 执行模块接收译码模块提取并符号扩展后的 32 位立即数，是 ALU 操作数 2 的候选（非 R 型时选用），也参与跳转目标计算
ex.io.aluop1_source:= id.io.ex_aluop1_source // 执行模块接收译码模块的 1 位选择信号：ALU 第一个输入选寄存器（0）还是选 PC（1）
ex.io.aluop2_source:= id.io.ex_aluop2_source // 执行模块接收译码模块的 1 位选择信号：ALU 第二个输入选寄存器（0）还是选立即数（1）


// lab1(cpu) end（补全部分到此结束，下面是框架给好的访存与写回连线）


mem.io.alu_result:= ex.io.mem_alu_result // 访存地址来源：执行模块的 ALU 结果就是 load/store 的访存地址（基址 rs1 + 偏移立即数）；非访存指令时这个值访存模块不用
mem.io.reg2_data:= regs.io.read_data2 // 待写入内存的数据：store 指令要写的是 rs2 寄存器的值，所以从寄存器堆读端口 2 直接送访存模块（注意与送 Execute 的是同一根线分叉）
mem.io.memory_read_enable:= id.io.memory_read_enable // 读内存使能：译码判断是 L 型（load）时为真，访存模块据此把读回的数据做字节选择与扩展
mem.io.memory_write_enable:= id.io.memory_write_enable // 写内存使能：译码判断是 S 型（store）时为真，访存模块据此产生写使能与字节写掩码
mem.io.funct3:= inst_fetch.io.instruction(14, 12) // funct3 直达访存模块：从指令 [14:12] 切出 3 位，告诉访存模块读/写多少字节（lb/lh/lw、sb/sh/sw）以及 load 时符号扩展还是零扩展；这里不经译码转手，直接从指令切
/*
| 访存需要的信息 | 来源 |
| 访问地址 | 执行模块计算结果 |
| 待写入的数据 | 第二个源寄存器的数据 |
| 是否读、是否写 | 译码控制信号 |
| 读写多少字节、如何扩展 | 指令中的 `funct3` |

*/


// 下面五根线把访存模块的内存接口束转接到 CPU 对外接口。
// 第一行是全文件最值得讲的一行：发给外界的地址不是原样转发，而是
// Cat(0.U(3.W), 原地址低 29 位)——高 3 位清零、低 29 位保留。
// Cat(a, b) 把 a 放在高位、b 放在低位拼接；0.U(3.W) 是 3 位宽的 0；
// 切片 address(28, 0) 即 AddrBits-1-SlaveDeviceCountBits=28 到 0。
// 为什么清零：高 3 位已经单独作为 deviceSelect 告诉外界选哪个设备了，
// 设备内部只需要窗口内偏移；不清零的话每个设备都要自己再译码高位，
// 且同一设备被映射到不同窗口时行为不一致。
io.memory_bundle.address:= Cat(0.U(Parameters.SlaveDeviceCountBits.W),mem.io.memory_bundle.address(Parameters.AddrBits - 1 - Parameters.SlaveDeviceCountBits, 0)) // 将访存地址发给外界内存/外设：高 3 位清零（已由 deviceSelect 单独译码选设备）、低 29 位是设备窗口内偏移
io.memory_bundle.write_enable:= mem.io.memory_bundle.write_enable // 将访存模块的写使能转发给外界：为真时外界在时钟沿把 write_data 按 write_strobe 掩码写入选中设备
io.memory_bundle.write_data:= mem.io.memory_bundle.write_data // 将访存模块整理好的写数据转发给外界：sb/sh 时数据已移位到目标字节位置，与掩码配合使用
io.memory_bundle.write_strobe:= mem.io.memory_bundle.write_strobe // 将字节写掩码转发给外界：4 位，每位对应一个字节是否写入（如 sb 只开一位、sw 四位全开）
mem.io.memory_bundle.read_data:= io.memory_bundle.read_data // 反方向：外界读回的 32 位数据送回访存模块，由它按 funct3 和地址低位做字节选择与符号/零扩展后交给写回；注意这根线方向与上面四根相反，因为 RAMBundle 经 Flipped 后 read_data 在 CPU 侧是输入

wb.io.instruction_address:= inst_fetch.io.instruction_address // 写回模块接收当前 PC：jal/jalr 要把返回地址 PC+4 写回 rd，这个 +4 在写回模块内部算
wb.io.alu_result:= ex.io.mem_alu_result // 写回模块接收 ALU 结果：普通运算指令（add/addi/lui/auipc 等）写回的就是它；与送访存的是同一根线分叉
wb.io.memory_read_data:= mem.io.wb_memory_read_data // 写回模块接收访存模块整理好的 load 数据：load 指令写回的是它（已完成字节选择与扩展）
wb.io.regs_write_source:= id.io.wb_reg_write_source // 写回模块接收译码给的 2 位来源选择信号：0=ALU 结果、1=内存数据、3=PC+4，决定上面三路数据选哪一路写回寄存器
} // CPU 顶层模块定义结束：六个子模块的全部端口至此都有了驱动
