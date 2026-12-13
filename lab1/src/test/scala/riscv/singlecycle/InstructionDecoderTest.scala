// Copyright 2022 hrpccs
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

// ============================================================================
// 测试对象：InstructionDecode（译码模块）
// 测试内容：对每种类型各取一条代表性指令，检查译码输出的全部控制信号是否正确。
// 测试方法：用 poke 把一条指令的 32 位机器码送进译码器输入端，然后用 expect
//           逐项检查输出：ALU 操作数选择、立即数、寄存器读写地址/使能、
//           访存使能、写回数据来源。测完一条就 c.clock.step() 推进一步时钟，
//           再 poke 下一条指令。
// 覆盖的 9 条指令：L 型 lw、S 型 sw、I 型 andi、B 型 bge、R 型 add、
//                  U 型 lui、J 型 jal、I 型 jalr、U 型 auipc。
// 信号编码速查（定义在 riscv/core/InstructionDecode.scala，答题可对照）：
//   ex_aluop1_source：0=Register（选寄存器 rs1 的值），
//                     1=InstructionAddress（选 PC）；只有 auipc、B 型、jal 选 PC，
//                     因为它们要算 PC+立即数；lui 选寄存器是特例，见 lui 段。
//   ex_aluop2_source：0=Register（选 rs2 的值），1=Immediate（选立即数）；
//                     只有 R 型选寄存器，其余格式一律选立即数。
//                     ★这正是 lab1 在译码模块补全的信号之一（按 opcode 是否为
//                     R 型 RM=0110011 二选一）。
//   memory_read_enable：仅 L 型为真；memory_write_enable：仅 S 型为真。
//                     ★这两个也是 lab1 补全的信号（直接由 opcode 判断）。
//   wb_reg_write_source：0=ALUResult，1=Memory，3=NextInstructionAddress（PC+4）。
//                     ★lab1 补全的信号：L 型选 Memory，jal/jalr 选 PC+4，其余选 ALU。
//   reg_write_enable：R/I/L 型、lui、auipc、jal、jalr 为真；S 型、B 型为假
//                     （一个写内存、一个只决定跳转，都不写寄存器）。
//   reg_write_address 恒等于指令 [11:7] 位（rd 字段）；S/B 型没有 rd，
//                     那几位是立即数的一部分，本测试对这两型不检查它。
//   regs_reg2_read_address 恒等于指令 [24:20] 位（rs2 字段）；
//   regs_reg1_read_address 一般等于 [19:15] 位（rs1 字段），唯独 lui 被强制为 0。
// 立即数提取（译码模块按 opcode 用 MuxLookup 拼接并符号扩展到 32 位）：
//   I/L/jalr 型取 [31:20]；S 型拼 [31:25] 与 [11:7]；
//   B 型拼 [31]/[7]/[30:25]/[11:8] 并在最低位补 0；
//   lui/auipc 取 [31:12] 并在低 12 位补 0（即左移 12 位）；
//   jal 拼 [31]/[19:12]/[20]/[30:21] 并在最低位补 0。
//   本测试 9 条指令的立即数都是小的正数，所以只验了拼接位置，
//   没有验负立即数的符号扩展（老师追问可如此答）。
// 译码模块是纯组合逻辑（无寄存器）：poke 指令后输出立刻变化，expect 不需要
//   等时钟；每段末尾的 c.clock.step() 只是把 9 条指令分隔到不同周期、
//   让波形好看，不是功能必需。注意每段只检查与该指令相关的那部分信号，
//   没写 expect 的信号不代表它不重要，只是本用例没断言（例如 bge 段没查
//   reg_write_enable 应为假、add 段没查访存使能应为假）。
// 怎么运行：在 lab1 目录下执行
//             sbt "testOnly riscv.singlecycle.InstructionDecoderTest"
// 可能的验收问题：
//   问：为什么只有 R 型的 aluop2 选寄存器？
//   答：只有 R 型两个操作数都在寄存器里；其余格式的第二个操作数都是
//       立即数（偏移、常数或跳转距离），所以按 opcode 一刀切即可。
//   问：lui 和 auipc 都是 U 型，为什么 aluop1 一个选寄存器一个选 PC？
//   答：lui 算 0+(imm<<12)，操作数 1 用 x0 的值 0（译码把 rs1 读地址
//       强制为 0）；auipc 算 PC+(imm<<12)，操作数 1 必须选 PC。
//   问：jal/jalr 写回为什么选 NextInstructionAddress？
//   答：它们要把返回地址 PC+4 存进 rd，ALU 算的是跳转目标、不是要写回
//       的值，所以写回来源单独选 PC+4 这一路。
//   问：lw 的写回为什么不选 ALU 结果？
//   答：lw 时 ALU 算的是访存地址 rs1+偏移，真正要写进 rd 的是内存读回
//       的数据，所以选 Memory；sw 则根本不写寄存器。
// ============================================================================

package riscv.singlecycle // 本文件属于 riscv.singlecycle 包，运行命令里要用这个全限定名

import chisel3._ // Chisel 核心库：提供 .U、.B 等硬件字面量语法
import chiseltest._ // ChiselTest 库：提供 test、poke、expect、clock.step 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import riscv.TestAnnotations // 共用仿真标注：Verilator 后端 + 写 VCD 波形（见 TestAnnotations.scala）
import riscv.core.{ALUOp1Source, ALUOp2Source, RegWriteSource, InstructionDecode, InstructionTypes} // 被测模块 InstructionDecode 及三个信号编码对象；InstructionTypes 本文件没有直接引用（期望值用的是编码对象），是冗余 import

class InstructionDecoderTest extends AnyFlatSpec with ChiselScalatestTester{ // 测试类：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 入口（原代码花括号前没空格）
  behavior of "InstructionDecoder of Single Cycle CPU" // 声明用例描述的是“单周期 CPU 的译码模块”的行为
  it should "produce correct control signal" in { // 定义用例：标题为 produce correct control signal（产生正确的控制信号）；9 条指令在同一个用例里顺序测
    test(new InstructionDecode).withAnnotations(TestAnnotations.annos) { c => // 实例化译码模块并启动仿真（Verilator + 写波形）；c 是模块句柄，唯一输入是 c.io.instruction

      // ---- L 型：lw x3, 4(x1)（从内存读一个字到 x3，地址 = x1 + 4）----
      // 机器码拆解：opcode = 0000011（L 型），rd = 3，funct3 = 010（lw），
      //            rs1 = 1，立即数 = 指令 31:20 位 = 4（L 型与 I 型共用同一种立即数格式）
      // 逐字段对照：imm[31:20]=000000000100，rs1[19:15]=00001，
      // funct3[14:12]=010（010 表示读整个字 lw；000=lb、100=lbu 等靠 funct3 区分，
      // 但译码模块不看 funct3，字节选择与扩展在访存模块按 funct3 做），
      // rd[11:7]=00011，opcode[6:0]=0000011。
      c.io.instruction.poke(0x0040A183L.U)  // lw x3, 4(x1)（原注释）——把 lw 机器码 poke 进译码器；组合逻辑立刻给出全部控制信号，下面逐项 expect
      // ALU 操作数 1 来自寄存器（访存地址 = rs1 + 立即数，基址在寄存器里）
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // 期望编码 0：ALU 的 op1 选 reg1_data（x1 的值）作访存基址；用编码对象写期望值比写裸数字 0 可读
      // ALU 操作数 2 来自立即数（地址偏移 4 不是寄存器里的值）
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望编码 1：ALU 的 op2 选立即数 4，于是 ALU 算出访存地址 x1+4；★lab1 补全信号（非 R 型一律选立即数）
      // 提取出的立即数就是偏移量 4
      c.io.ex_immediate.expect(4.U) // 期望立即数=4：[31:20] 位提取后符号扩展，符号位为 0 所以高位补 0，结果仍是 4
      // 读 rs1（x1）作基址
      c.io.regs_reg1_read_address.expect(1.U) // 期望读地址 1：译码把 rs1 字段 [19:15]=00001 原样送到寄存器堆读端口 1
      // load 指令要写寄存器（把读到的数据存进 rd）
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：L 型在 reg_write_enable 的或逻辑里（R/I/L/lui/auipc/jal/jalr 为真）
      c.io.reg_write_address.expect(3.U) // 期望写地址 3：等于 rd 字段 [11:7]=00011，读到的数据将写进 x3
      // 写回数据来自内存（不是 ALU 结果，ALU 在这里只负责算地址）
      c.io.wb_reg_write_source.expect(RegWriteSource.Memory) // 期望编码 1：写回选内存读数据；★lab1 补全信号（L 型优先选 Memory）
      // 只有 L 型读内存
      c.io.memory_read_enable.expect(true.B) // 期望读内存使能为真：opcode=0000011 是 L 型；★lab1 补全信号
      c.io.memory_write_enable.expect(false.B) // 期望写内存使能为假：一条指令不可能同时读写内存，L 型不写；★lab1 补全信号
      c.clock.step() // 推进 1 个周期把本条指令与下一条分隔开（组合逻辑不需要，纯粹对齐节奏、方便看波形）


      // ---- S 型：sw x10, 4(x0)（把 x10 的值存到内存，地址 = x0 + 4）----
      // 机器码拆解：opcode = 0100011（S 型），rs2 = 10（待存的数据），rs1 = 0，
      //            funct3 = 010（sw），立即数 = 4（S 型立即数由 31:25 与 11:7 位拼成）
      // 逐字段对照：imm[11:5]=[31:25]=0000000，rs2[24:20]=01010，
      // rs1[19:15]=00000，funct3[14:12]=010（sw 存整个字；000=sb、001=sh），
      // imm[4:0]=[11:7]=00100，opcode[6:0]=0100011。注意 S 型没有 rd，
      // [11:7] 位是立即数低 5 位，所以本段不检查 reg_write_address。
      c.io.instruction.poke(0x00a02223L.U) // sw x10, 4(x0)（原注释）——换成 sw 机器码，poke 覆盖上一条指令
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // 期望选寄存器：ALU 的 op1 选 rs1（x0）的值 0 作访存基址
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选偏移 4，算出访存地址 x0+4=4；★lab1 补全信号
      c.io.ex_immediate.expect(4.U) // 期望立即数=4：由 [31:25]=0000000 与 [11:7]=00100 拼成 000000000100，符号扩展后为 4；这验证 S 型立即数的拼接位置
      c.io.regs_reg1_read_address.expect(0.U) // 期望读地址 0：rs1 字段是 00000，读 x0 得到基址 0
      // 读 rs2（x10）作待写入的数据
      c.io.regs_reg2_read_address.expect(10.U) // 期望读地址 10：rs2 字段 [24:20]=01010，寄存器堆读端口 2 读出 x10 作为要存入内存的数据
      // 只有 S 型写内存
      c.io.memory_write_enable.expect(true.B) // 期望写内存使能为真：opcode=0100011 是 S 型；★lab1 补全信号
      // store 指令写的是内存，不写寄存器
      c.io.reg_write_enable.expect(false.B) // 期望寄存器写使能为假：S 型不在写寄存器的 opcode 列表里；本段没查 memory_read_enable（应为假）和 wb_reg_write_source（不写寄存器时无意义）
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）


      // ---- I 型：andi x3, x9, 24（x3 = x9 & 24）----
      // 机器码拆解：opcode = 0010011（I 型），rd = 3，funct3 = 111（andi），
      //            rs1 = 9，立即数 = 指令 31:20 位 = 24
      // 逐字段对照：imm[31:20]=000000011000（=24），rs1[19:15]=01001，
      // funct3[14:12]=111（andi；译码模块不看 funct3，具体做与/或/加由
      // Execute 里的 ALUControl 按 funct3 决定），rd[11:7]=00011，
      // opcode[6:0]=0010011。
      c.io.instruction.poke(0x0184F193L.U) // andi x3, x9, 24（原注释）——换成 andi 机器码
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // 期望选寄存器：ALU 的 op1 选 x9 的值
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选 24，做 x9 与 24 的按位与；★lab1 补全信号
      c.io.ex_immediate.expect(24.U) // 期望立即数=24：[31:20] 提取并符号扩展（符号位 0），结果 24
      c.io.regs_reg1_read_address.expect(9.U) // 期望读地址 9：rs1 字段 01001，读 x9
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：I 型算术指令要把结果写回 rd
      c.io.reg_write_address.expect(3.U) // 期望写地址 3：rd 字段 00011，结果写进 x3
      // I 型算术指令的结果来自 ALU
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult) // 期望编码 0：写回选 ALU 结果（既不是 load 也不是 jal/jalr，落到默认分支）；★lab1 补全信号
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）；本段没查访存使能（都应为假）


      // ---- B 型：bge x2, x4, 16（若 x2 >= x4（有符号）则跳到 PC + 16）----
      // 机器码拆解：opcode = 1100011（B 型），funct3 = 101（bge），rs1 = 2，rs2 = 4，
      //            立即数 = 16（B 型立即数由 31/7/30:25/11:8 位拼成，最低位补 0）
      // 逐字段对照：imm[12]=[31]=0，imm[10:5]=[30:25]=000000，
      // rs2[24:20]=00100，rs1[19:15]=00010，funct3[14:12]=101（bge 有符号
      // 大于等于；000=beq、001=bne、100=blt 等，条件判断在 Execute 里做，
      // 译码模块不看 funct3），imm[4:1]=[11:8]=1000，imm[11]=[7]=0，
      // opcode[6:0]=1100011；拼出立即数二进制 0_0_000000_1000_0 = 16。
      // B 型没有 rd，[11:7] 位是立即数的一部分，所以不查 reg_write_address。
      c.io.instruction.poke(0x00415863L.U) // bge x2, x4, 16（原注释）——换成 bge 机器码
      // ALU 操作数 1 选指令地址 PC：分支目标地址 = PC + 立即数，由 ALU 做加法
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress) // 期望编码 1：B 型在选 PC 的三类里（auipc/B/jal），ALU 的 op1 选当前 PC
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选偏移 16，算出分支目标 PC+16；★lab1 补全信号
      c.io.ex_immediate.expect(16.U) // 期望立即数=16：验证 B 型立即数四段拼接（[31]/[7]/[30:25]/[11:8] 加最低位补 0）的位置正确
      // 分支要比较两个寄存器，所以 rs1、rs2 都要读
      c.io.regs_reg1_read_address.expect(2.U) // 期望读地址 2：rs1 字段 00010，读 x2 参与比较
      c.io.regs_reg2_read_address.expect(4.U) // 期望读地址 4：rs2 字段 00100，读 x4 参与比较；注意 ALU 的两个操作数此时是 PC 与立即数，比较用的是寄存器堆直出的两个值，不走 ALU
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）；本段没查 reg_write_enable（B 型应为假）和访存使能（都应为假）


      // ---- R 型：add x3, x1, x2（x3 = x1 + x2）----
      // 机器码拆解：opcode = 0110011（R 型），rd = 3，funct3 = 000，rs1 = 1，
      //            rs2 = 2，funct7 = 0000000（funct7(5)=0 表示 add，为 1 则是 sub）
      // 逐字段对照：funct7[31:25]=0000000，rs2[24:20]=00010，
      // rs1[19:15]=00001，funct3[14:12]=000，rd[11:7]=00011，
      // opcode[6:0]=0110011（代码里叫 InstructionTypes.RM）。
      c.io.instruction.poke(0x002081b3L.U) // add（原注释）——换成 add 机器码（与 ExecuteTest 第一段同类，但 rs1/rs2 换成了 1/2）
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // 期望选寄存器：ALU 的 op1 选 x1 的值
      // 只有 R 型的 ALU 操作数 2 来自寄存器（两个操作数都在寄存器里）
      c.io.ex_aluop2_source.expect(ALUOp2Source.Register) // ★期望编码 0：9 条指令里唯一选寄存器的 aluop2，正是 lab1 补全逻辑“opcode 是 R 型才选寄存器”的肯定分支
      c.io.regs_reg1_read_address.expect(1.U) // 期望读地址 1：rs1 字段 00001，读 x1
      c.io.regs_reg2_read_address.expect(2.U) // 期望读地址 2：rs2 字段 00010，读 x2；R 型两个源寄存器都要读
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：R 型要把运算结果写回 rd
      c.io.reg_write_address.expect(3.U) // 期望写地址 3：rd 字段 00011，结果写进 x3
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）；本段没查 ex_immediate（R 型无立即数，输出是默认拼接值，无意义）和访存使能


      // ---- U 型：lui x5, 2（x5 = 2 << 12）----
      // 机器码拆解：opcode = 0110111（lui），rd = 5，立即数 = 指令 31:12 位 = 2，
      //            译码后左移 12 位得到 2 << 12 = 8192
      // 逐字段对照：imm[31:12]=00000000000000000010（=2），rd[11:7]=00101，
      // opcode[6:0]=0110111。U 型没有 rs1/rs2/funct3，[19:15] 位是立即数
      // 的一部分（本例恰好为 0），所以下面两行是 lui 的特殊处理。
      c.io.instruction.poke(0x000022b7L.U)  // lui x5, 2（原注释）——换成 lui 机器码
      // 译码把 rs1 读地址强制为 0 号寄存器（x0 恒为 0），lui 不需要读寄存器
      c.io.regs_reg1_read_address.expect(0.U) // ★期望读地址 0：译码模块对 lui 做 Mux 特判，opcode 是 lui 就把 reg1 读地址钳为 0，读出 x0 的值 0 当 ALU 操作数 1
      // 注意：lui 的 ALU 操作数 1 选寄存器而不是 PC，因为 lui 是用 ALU 算
      // 0 + (imm << 12)，操作数 1 就是 x0 的值 0；见译码模块对 lui 的处理
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // little special, see how ID and EX treat lui（原注释：有点特殊，看 ID 和 EX 如何处理 lui）——期望选寄存器而非 PC，与 auipc 正好相反，是老师最爱问的一行
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选左移后的立即数 8192，于是 ALU 算 0+8192；★lab1 补全信号
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：lui 要把构造出的常数写进 rd
      c.io.reg_write_address.expect(5.U) // 期望写地址 5：rd 字段 00101，结果写进 x5
      c.io.ex_immediate.expect((2 << 12).U) // 期望立即数=2<<12=8192：译码把 [31:12] 位放到高位、低 12 位补 0；期望值直接用 Scala 移位表达式写，一眼能看出算法
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult) // 期望写回选 ALU 结果：lui 的结果就是 ALU 算的 0+8192；★lab1 补全信号的默认分支
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）


      // ---- J 型：jal x5, 8（跳到 PC + 8，并把返回地址 PC + 4 存进 x5）----
      // 机器码拆解：opcode = 1101111（jal），rd = 5，立即数 = 8
      //            （J 型立即数由 31/19:12/20/30:21 位拼成，最低位补 0）
      // 逐字段对照：imm[20]=[31]=0，imm[10:1]=[30:21]=0000000100，
      // imm[11]=[20]=0，imm[19:12]=[19:12]=00000000，rd[11:7]=00101，
      // opcode[6:0]=1101111；拼出立即数 = 8（最低位补 0，所以偏移恒为偶数）。
      c.io.instruction.poke(0x008002efL.U) // jal x5, 8（原注释）——换成 jal 机器码
      // 跳转目标 = PC + 立即数，所以 ALU 操作数 1 选指令地址
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress) // 期望编码 1：jal 在选 PC 的三类里（auipc/B/jal），ALU 的 op1 选当前 PC 算跳转目标
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选偏移 8，算出目标 PC+8；★lab1 补全信号
      c.io.ex_immediate.expect(8.U) // 期望立即数=8：验证 J 型立即数四段拼接（[31]/[19:12]/[20]/[30:21] 加最低位补 0）的位置正确
      // 写回数据是下一条指令地址 PC + 4（返回地址），不是 ALU 结果
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress) // ★期望编码 3：写回选 PC+4 存入 rd 作返回地址；ALU 算的目标地址只给取指模块用，不写回。★lab1 补全信号
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：jal 要把返回地址写进 rd（rd=x0 时就是无条件跳转的 j 伪指令）
      c.io.reg_write_address.expect(5.U) // 期望写地址 5：rd 字段 00101，返回地址写进 x5
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）


      // ---- I 型：jalr x5, x1, 8（跳到 x1 + 8，并把返回地址 PC + 4 存进 x5）----
      // 机器码拆解：opcode = 1100111（jalr），rd = 5，funct3 = 000，rs1 = 1，
      //            立即数 = 指令 31:20 位 = 8
      // 逐字段对照：imm[31:20]=000000001000（=8），rs1[19:15]=00001，
      // funct3[14:12]=000（jalr 固定为 000），rd[11:7]=00101，
      // opcode[6:0]=1100111。jalr 的 opcode 与 I 型算术（0010011）不同，
      // 但立即数格式与 I 型相同，所以译码的立即数表里 jalr 与 I/L 同组。
      c.io.instruction.poke(0x008082E7L.U)  // jalr x5, x1, 8（原注释）——换成 jalr 机器码
      // 与 jal 不同：jalr 的目标地址 = 寄存器值 + 立即数，基址在寄存器里
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // ★期望选寄存器：jalr 不在选 PC 的三类里，ALU 的 op1 选 x1 的值作基址——与 jal 的关键区别，老师爱问
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选偏移 8，算出目标 x1+8；★lab1 补全信号
      c.io.regs_reg1_read_address.expect(1.U) // 期望读地址 1：rs1 字段 00001，读 x1 作跳转基址（函数返回 ret 就是 jalr x0, ra, 0）
      c.io.ex_immediate.expect(8.U) // 期望立即数=8：[31:20] 提取并符号扩展，结果 8
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress) // 期望编码 3：与 jal 一样写回返回地址 PC+4；★lab1 补全信号（jal 与 jalr 同组）
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：jalr 要把返回地址写进 rd
      c.io.reg_write_address.expect(5.U) // 期望写地址 5：rd 字段 00101，返回地址写进 x5
      c.clock.step() // 推进 1 个周期分隔指令（组合逻辑不需要）


      // ---- U 型：auipc x2, 7（x2 = PC + (7 << 12)）----
      // 机器码拆解：opcode = 0010111（auipc），rd = 2，立即数 = 指令 31:12 位 = 7，
      //            译码后左移 12 位得到 7 << 12
      // 逐字段对照：imm[31:12]=00000000000000000111（=7），rd[11:7]=00010，
      // opcode[6:0]=0010111。与 lui 只差 opcode，立即数提取方式完全相同，
      // 区别只在 ALU 操作数 1 选 PC 还是选 x0。
      c.io.instruction.poke(0x00007117L.U) // auipc x2, 7（原注释）——换成 auipc 机器码，最后一条
      // auipc 是 PC + 立即数，所以 ALU 操作数 1 选指令地址（与 lui 的关键区别）
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress) // ★期望编码 1：auipc 在选 PC 的三类里，ALU 的 op1 选当前 PC；与 lui 段对照记：lui 选寄存器（x0）、auipc 选 PC
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate) // 期望选立即数：ALU 的 op2 选 7<<12，算出 PC+(7<<12)，常用于构造 PC 相对地址；★lab1 补全信号
      c.io.ex_immediate.expect((7 << 12).U) // 期望立即数=7<<12=28672：[31:12] 放高位、低 12 位补 0，与 lui 同一种提取
      c.io.reg_write_enable.expect(true.B) // 期望写使能为真：auipc 要把 PC+立即数写进 rd
      c.io.reg_write_address.expect(2.U) // 期望写地址 2：rd 字段 00010，结果写进 x2
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult) // 期望写回选 ALU 结果：auipc 的结果就是 ALU 算的 PC+(7<<12)；★lab1 补全信号的默认分支
      c.clock.step() // 推进 1 个周期收尾（组合逻辑不需要，只是与前面各段保持一致）

    } // test 花括号结束：9 条指令全部测完，仿真收尾，写出 VCD 波形
  } // it should 用例定义结束
} // InstructionDecoderTest 类定义结束
