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
文件头说明（lab1 与 lab2 共用同一份，本文件两处内容完全相同）
角色：ALU 的“译码员”。纯组合逻辑：看指令的 opcode、funct3、funct7 三个字段，
  查表决定 ALU 这次做哪种运算，输出 alu_funct 给 ALU。它不碰数据，只产生控制信号。
输入输出：输入 opcode（7 位，指令 [6:0]）、funct3（3 位，指令 [14:12]）、
  funct7（7 位，指令 [31:25]）；输出 alu_funct（ALUFunctions 枚举）。
  大白话：指令编码进来，“做加法还是减法”的决定出去。
与邻居的连接：Execute 从当前指令切出三个字段喂给它，再把 alu_funct 接到 ALU 的 func。
  opcode 的取值定义在 InstructionDecode.scala 的 InstructionTypes 和 Instructions 里，
  funct3 的含义定义在 InstructionsTypeI、InstructionsTypeR 等对象里（同包，可直接引用）。
核心思想（验收重点）：只有 R 型和 I 型算术指令需要靠 funct3 细分运算；
  B、L、S、jal、jalr、lui、auipc 借 ALU 都是做加法（算地址或 0 加立即数），直接给 add。
验收可能问：
  问：add 和 sub 的 opcode、funct3 都相同，怎么区分？答：看 funct7 第 5 位，
      add 的 funct7=0000000、sub 的 funct7=0100000，第 5 位 0 是加、1 是减。
  问：srl 和 sra 怎么区分？答：同样看 funct7 第 5 位，0 是逻辑右移、1 是算术右移。
  问：lw 为什么让 ALU 做加法？答：访存地址等于 rs1 加立即数，复用 ALU 加法器算地址，
      真正的数据从内存读、不经 ALU。
  问：没列出的 opcode（如 CSR 指令 1110011、fence）输出什么？答：保持默认值 zero，
      ALU 结果为 0；CSR 的新值由 Execute 另行计算，不走 ALU。
*/

// 包声明：riscv.core 包，与 ALU、Execute、InstructionDecode 同包，
// 所以下面能直接引用 InstructionTypes、InstructionsTypeI 等同包定义，不必 import。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、Input、Output、UInt、switch/is、Mux 来自这里。
import chisel3._
// 导入 Chisel 工具库：下面用到的 MuxLookup（按 key 查表的多路选择器）就在 chisel3.util 里。
import chisel3.util._

// 定义类 ALUControl 继承 Module：纯组合逻辑模块，无寄存器。
class ALUControl extends Module {
  // 声明接口 io：IO 把匿名 Bundle 变成模块端口，后面用 io.opcode 等访问。
  val io = IO(new Bundle {
    // 输入 opcode，7 位：指令的 [6:0] 字段，决定指令大类（R 型、I 型、访存、分支等）。
    // Execute 用 io.instruction(6, 0) 切出来喂给它。
    val opcode = Input(UInt(7.W))
    // 输入 funct3，3 位：指令的 [14:12] 字段，在同一 opcode 大类内细分具体指令，
    // 如 R 型里 funct3=000 是 add/sub、001 是 sll、010 是 slt。
    val funct3 = Input(UInt(3.W))
    // 输入 funct7，7 位：指令的 [31:25] 字段，只对 R 型和移位类 I 型有意义；
    // 本模块实际只看它的第 5 位（区分 add/sub、srl/sra）。注意对 I 型算术指令
    // 这 7 位其实是立即数的高位，所以不能乱看——只有 funct3=101 的右移类才看。
    val funct7 = Input(UInt(7.W))

    // 输出 alu_funct，ALUFunctions 枚举类型：告诉 ALU 做哪种运算，接 ALU 的 func 输入。
    // 用枚举而非裸数字，类型对不上编译期就报错。
    val alu_funct = Output(ALUFunctions())
  // 接口定义结束。
  })

  // 先给 alu_funct 默认值 zero：保证任何 opcode 下输出都有驱动（组合逻辑铁律），
  // 后面 switch 里命中的分支再覆盖它——Chisel 里后赋值覆盖先赋值。
  // 没被 switch 列出的 opcode（CSR、fence、ecall 等）就保持 zero，ALU 输出 0。
  io.alu_funct := ALUFunctions.zero

  // switch(io.opcode)：按指令大类分情况，相当于 Verilog 的 case。
  switch(io.opcode) {
    // 情况一：opcode 是 I 型算术（InstructionTypes.I = 0010011），如 addi、andi、slli。
    // 这类指令一个操作数是寄存器、另一个是立即数，运算种类由 funct3 决定。
    is(InstructionTypes.I) {
      // 用 MuxLookup 按 funct3 查表选运算：MuxLookup 是 chisel3.util 的查表多路选择器，
      // 第一个参数是查找键（funct3），第二个是查不到时的默认值，第三个是键值对表。
      // 这里把查表结果赋给 alu_funct，覆盖第 29 行的默认值。
      io.alu_funct := MuxLookup(
        // 查找键：funct3（3 位），下面表里每行左边就是 funct3 的一种取值。
        io.funct3,
        // 默认值 zero：funct3 查不到时输出 zero。实际上 funct3 只有 8 种取值、表里全列了，
        // 默认值用不上，但 MuxLookup 语法要求必须给，也保证输出恒有驱动。
        ALUFunctions.zero,
        // IndexedSeq(...) 是 Scala 的序列字面量，这里装查表用的键值对；
        // 每行写法是 键 -> 值，箭头左边是 funct3 取值、右边是对应的 ALU 运算。
        IndexedSeq(
          // funct3=000（addi）-> add：立即数加法。注意 I 型没有 subi，减立即数靠 addi 加负数。
          InstructionsTypeI.addi -> ALUFunctions.add,
          // funct3=001（slli）-> sll：立即数逻辑左移，移位量是立即数低 5 位（ALU 里取 op2 低 5 位）。
          InstructionsTypeI.slli -> ALUFunctions.sll,
          // funct3=010（slti）-> slt：与立即数作有符号小于比较。
          InstructionsTypeI.slti -> ALUFunctions.slt,
          // funct3=011（sltiu）-> sltu：与立即数作无符号小于比较。注意立即数先符号扩展再按
          // 无符号比较，这是 RISC-V 的规定（sltiu 的立即数仍符号扩展），扩展在译码阶段完成。
          InstructionsTypeI.sltiu -> ALUFunctions.sltu,
          // funct3=100（xori）-> xor：与立即数按位异或。
          InstructionsTypeI.xori -> ALUFunctions.xor,
          // funct3=110（ori）-> or：与立即数按位或。
          InstructionsTypeI.ori -> ALUFunctions.or,
          // funct3=111（andi）-> and：与立即数按位与，常作掩码。
          InstructionsTypeI.andi -> ALUFunctions.and,
          // funct3=101（右移类）-> 再用 Mux 二选一：funct7 第 5 位为 1 选 sra（srai，算术右移），
          // 为 0 选 srl（srli，逻辑右移）。Mux(条件, 真值, 假值) 是 Chisel 的二选一多路选择器。
          // 为什么看 funct7(5)：srai 的编码里 [31:25]=0100000，第 5 位是 1；srli 是 0000000。
          // 对移位指令，这 7 位不是立即数而是固定的 funct7，所以可以放心看。
          InstructionsTypeI.sri -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl)
        // 键值对表结束。表里 funct3 的 8 种取值 000 到 111 全部列齐。
        ),
      // MuxLookup 调用结束，赋值语句结束。
      )
    // I 型情况结束。
    }
    // 情况二：opcode 是 R 型（InstructionTypes.RM = 0110011），如 add、sub、sll。
    // 两个操作数都在寄存器里。名字 RM 是因为 R 型与 M 扩展（乘除）共用这个 opcode，
    // 靠 funct7 区分（M 扩展 funct7=0000001）；本实验没实现乘除，见下面说明。
    is(InstructionTypes.RM) {
      // 同样用 MuxLookup 按 funct3 查表，结果覆盖默认值赋给 alu_funct。
      io.alu_funct := MuxLookup(
        // 查找键：funct3。
        io.funct3,
        // 默认值 zero：查不到时输出 zero（表已列全 8 种，实际用不上，保证有驱动而已）。
        ALUFunctions.zero,
        // 键值对表开始：左边 funct3 取值，右边 ALU 运算。
        IndexedSeq(
          // funct3=000 -> Mux 二选一：funct7 第 5 位为 1 是 sub（funct7=0100000），
          // 为 0 是 add（funct7=0000000）。这是验收必问点：add/sub 的 opcode 和 funct3 完全相同，
          // 只能靠 funct7 第 5 位区分。
          InstructionsTypeR.add_sub -> Mux(io.funct7(5), ALUFunctions.sub, ALUFunctions.add),
          // funct3=001 -> sll：寄存器逻辑左移，移位量取 rs2 的低 5 位。
          InstructionsTypeR.sll -> ALUFunctions.sll,
          // funct3=010 -> slt：有符号小于比较。
          InstructionsTypeR.slt -> ALUFunctions.slt,
          // funct3=011 -> sltu：无符号小于比较。注意 I 型表里 010/011 顺序与这里一致，
          // 但 I 型 100 是 xori、101 是右移、110 是 ori、111 是 andi，R 型下面顺序略有不同，
          // 别背混：以 funct3 编码为准，表里逐行对齐。
          InstructionsTypeR.sltu -> ALUFunctions.sltu,
          // funct3=100 -> xor：按位异或。
          InstructionsTypeR.xor -> ALUFunctions.xor,
          // funct3=110 -> or：按位或。
          InstructionsTypeR.or -> ALUFunctions.or,
          // funct3=111 -> and：按位与。
          InstructionsTypeR.and -> ALUFunctions.and,
          // funct3=101（右移类）-> Mux 二选一：funct7 第 5 位为 1 是 sra（算术右移），
          // 为 0 是 srl（逻辑右移），与 I 型右移的区分方法完全相同。
          InstructionsTypeR.sr -> Mux(io.funct7(5), ALUFunctions.sra, ALUFunctions.srl)
        // 键值对表结束，funct3 八种取值列齐。
        ),
      // MuxLookup 调用结束。
      )
    // R 型情况结束。注意：这里没有检查 funct7 是否为 0000001（M 扩展乘除），
    // 所以 mul 等乘除指令会被误译成 add/sub 等基本运算——本实验不实现 M 扩展，
    // 程序里也不会出现乘除指令（编译时用软件库函数代替），验收被问就如实说明。
    }
    // 情况三：opcode 是 B 型分支（1100011），如 beq、bne。
    is(InstructionTypes.B) {
      // 分支指令让 ALU 做 add：算的是跳转目标地址 PC 加立即数（Execute 给 op1 选 PC、op2 选立即数）。
      // 分支条件是否成立由 Execute 里单独的比较逻辑判断，不走 ALU；
      // ALU 在这里只算目标地址，而且该结果其实没被用上（跳转地址 Execute 另行计算），
      // 给 add 只是保证行为确定、不产生乱信号。
      io.alu_funct := ALUFunctions.add
    // B 型情况结束。
    }
    // 情况四：opcode 是 L 型加载（0000011），如 lw、lb。
    is(InstructionTypes.L) {
      // 加载指令让 ALU 做 add：算访存地址 rs1 加立即数，结果送 MemoryAccess 作地址；
      // 真正写回寄存器的是从内存读回的数据，不经 ALU。
      io.alu_funct := ALUFunctions.add
    // L 型情况结束。
    }
    // 情况五：opcode 是 S 型存储（0100011），如 sw、sb。
    is(InstructionTypes.S) {
      // 存储指令同样让 ALU 做 add 算访存地址 rs1 加立即数；要存的数据是 rs2 的值，
      // 由 MemoryAccess 直接取，不经 ALU。
      io.alu_funct := ALUFunctions.add
    // S 型情况结束。
    }
    // 情况六：opcode 是 jal（1101111，无条件跳转并链接）。Instructions.jal 是具体指令的 opcode，
    // 所以查的是 Instructions 而不是 InstructionTypes 大类表。
    is(Instructions.jal) {
      // jal 让 ALU 做 add：形式上算 PC 加立即数即跳转目标；但跳转地址实际由 Execute 的
      // if_jump_address 另行算出，写回 rd 的是 PC 加 4（返回地址），ALU 结果并不被使用，
      // 给 add 保证行为确定。
      io.alu_funct := ALUFunctions.add
    // jal 情况结束。
    }
    // 情况七：opcode 是 jalr（1100111，寄存器间接跳转）。
    is(Instructions.jalr) {
      // jalr 让 ALU 做 add：形式上算 rs1 加立即数即跳转目标；实际跳转地址同样由 Execute
      // 另行计算、写回 rd 的是 PC 加 4，ALU 结果未被使用。
      io.alu_funct := ALUFunctions.add
    // jalr 情况结束。
    }
    // 情况八：opcode 是 lui（0110111，装载高位立即数）。
    is(Instructions.lui) {
      // lui 让 ALU 做 add：译码时把 rs1 读地址强制成 x0（恒为 0），Execute 给 op1 选寄存器值 0、
      // op2 选立即数左移 12 位后的值，ALU 算 0 加该立即数，结果就是 lui 要装入 rd 的值。
      // 这是借加法器实现“直通”的小技巧，验收常问。
      io.alu_funct := ALUFunctions.add
    // lui 情况结束。
    }
    // 情况九：opcode 是 auipc（0010111，PC 加高位立即数）。
    is(Instructions.auipc) {
      // auipc 让 ALU 做 add：op1 选 PC、op2 选立即数左移 12 位后的值，
      // 结果 PC 加该立即数写回 rd，常用于构造 32 位地址或跳转偏移的基址。
      io.alu_funct := ALUFunctions.add
    // auipc 情况结束。
    }
  // switch 结束。未列出的 opcode（CSR 的 1110011、fence 的 0001111、非法编码等）
  // 不进任何分支，alu_funct 保持第 29 行的默认值 zero。
  }
// ALUControl 类定义结束，文件结束。纯组合逻辑，无寄存器。
}
