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
Execute.scala —— 执行模块（EX 阶段），Lab2 版
角色：单周期 CPU 的“计算器”，纯组合逻辑（无寄存器）。干三件事：
1) 普通指令：按 ID 的选择信号把两个操作数喂给 ALU，算出结果（运算值或访存地址）；
2) 跳转判断：jal/jalr 无条件跳，分支指令比较 rs1/rs2 决定跳不跳，并算出目标地址；
3) Lab2 新增：CSR 新值计算——根据 funct3 选
覆盖/置位/清位公式，算出要写回 CSR 的新值。
输入（大白话）：当前指令和它的地址 PC；寄存器堆读出的 rs1/rs2 值；ID 拼好的立即数；
ID 给的两个 ALU 操作数选择信号；Lab2 新增 CSR 模块读出的 CSR 旧值。
输出（大白话）：ALU 结果（送 MEM 当访存地址、送 WB 当写回候选）；
Lab2 新增 CSR 新值（送 CSR 模块写口）；跳转标志和跳转目标地址（送 IF，
同时也被 CLINT 读取用来定中断返回地址）。
与邻居的连接：上游 IF（指令/PC）、寄存器堆（rs1/rs2）、ID（立即数/选择信号）、
CSR 模块（旧值）；下游 MEM、WB、IF、CLINT、CSR 模块，连线都在 CPU.scala。
内部还例化了 ALU 和 ALUControl 两个子模块：ALUControl 看 opcode/funct3/funct7
决定 ALU 做哪种运算，本模块只负责选操作数和转接控制信号。
Lab2 相对 Lab1 新增：csr_reg_read_data 输入口、csr_reg_write_data 输出口，
以及文件后半段整段 CSR 新值计算；ALU 通路和跳转判断与 Lab1 相同。
最关键的一句话：CSR 旧值和新值是两条线——旧值经 WB 写回通用寄存器 rd，
新值经本模块输出写回 CSR 寄存器组。混了这两条，验收必挂。
可能的验收问题：
问1：csrrs 的新值公式是什么？为什么不用 ALU 算？
答：新值 = 旧值 | 源操作数；只是按位或，几行组合逻辑就够，借 ALU 还要改 ALUControl 编码，不划算。
问2：funct3 怎么区分寄存器版和立即数版？zimm 为什么零扩展不符号扩展？
答：funct3 最高位 funct3[2]=1 是立即数版；zimm 是 5 位无符号位掩码（如置 MIE 位用 01000=8），符号扩展会把高位全填 1，误置一堆位，所以必须零扩展。
问3：非 CSR 指令时 csr_reg_write_data 输出 0，会不会把 CSR 清零？
答：不会。真正决定写不写的是 ID 给的 csr_reg_write_enable，非 CSR 指令时为 0，数据口是什么都无所谓，输出 0 只是给个确定值。
问4：中断来时如果当前指令正好是跳转，mepc 应该存什么？本模块帮了什么忙？
答：存跳转目标地址而不是 PC+4，否则返回后会重复执行跳转指令；CLINT 正是读本模块的 if_jump_flag/if_jump_address 来做这个选择。
*/
package riscv.core // 包名：核心模块都在 riscv.core 包，可直接引用同包的 ALU、ALUControl、Instructions 等

import chisel3._ // Chisel 核心：Module、IO、Bundle、Mux、===、asSInt 等
import chisel3.util.{Cat, MuxLookup} // 只导入用到的两个工具：Cat 拼接位段（zimm 零扩展用）、MuxLookup 查表选择（分支条件和 CSR 公式用）
import riscv.Parameters // 全局参数：DataWidth=32、InstructionWidth=32、AddrWidth=32 等位宽

class Execute extends Module { // 执行模块定义；extends Module 是 Chisel 硬件模块固定写法
  val io = IO(new Bundle { // 端口集合，方向以本模块视角定义
    val instruction = Input(UInt(Parameters.InstructionWidth)) // 输入：当前 32 位指令，来自 IF；本模块自己切 opcode/funct3 做跳转和 CSR 判断
    val instruction_address = Input(UInt(Parameters.AddrWidth)) // 输入：当前指令地址 PC（32 位），来自 IF；算 PC+偏移、auipc 用
    val reg1_data = Input(UInt(Parameters.DataWidth)) // 输入：rs1 寄存器值（32 位），来自寄存器堆读口 1；CSR 寄存器版的源操作数也走这里
    val reg2_data = Input(UInt(Parameters.DataWidth)) // 输入：rs2 寄存器值（32 位），来自寄存器堆读口 2；分支比较和 R 型运算用
    val immediate = Input(UInt(Parameters.DataWidth)) // 输入：ID 拼好并扩展到 32 位的立即数；注意 CSR 的 zimm 不走这里，EX 直接从指令切
    val aluop1_source = Input(UInt(1.W)) // 输入：ALU 操作数 1 选择信号（0=rs1，1=PC），来自 ID
    val aluop2_source = Input(UInt(1.W)) // 输入：ALU 操作数 2 选择信号（0=rs2，1=立即数），来自 ID
    // 输入旧 CSR 值：CSRRS/CSRRC 需要与源操作数做位运算。
    val csr_reg_read_data = Input(UInt(Parameters.DataWidth)) // 输入（Lab2 新增）：CSR 模块按 ID 给的地址组合读出的旧值（32 位）；置位/清位公式要在旧值基础上改，覆盖写公式不用它

    val mem_alu_result = Output(UInt(Parameters.DataWidth)) // 输出：ALU 结果（32 位），送 MEM（load/store 时是访存地址）和 WB（写回候选）；名字带 mem 是历史命名
    // 输出准备写回 CSR 的新值，不是写回普通寄存器 rd 的旧值。
    val csr_reg_write_data = Output(UInt(Parameters.DataWidth)) // 输出（Lab2 新增）：算好的 CSR 新值（32 位），送 CSR 模块写口；时钟沿时在写使能有效下写入
    val if_jump_flag = Output(Bool()) // 输出：本拍是否普通跳转（1 位），送 IF 决定下一 PC，也送 CLINT 定中断返回地址
    val if_jump_address = Output(UInt(Parameters.DataWidth)) // 输出：普通跳转目标地址（32 位），送 IF 和 CLINT；不跳时此值无意义
  }) // 端口定义结束

  // 从 32 位指令取 [6:0] opcode、[14:12] funct3；CSR 指令属于 SYSTEM(opcode=0x73)。
  val opcode = io.instruction(6, 0) // 提取 opcode 字段：指令[6:0] 共 7 位，判 jal/jalr/分支/SYSTEM 类
  val funct3 = io.instruction(14, 12) // 提取 funct3 字段：指令[14:12] 共 3 位，判分支种类和六种 CSR 运算
  val funct7 = io.instruction(31, 25) // 提取 funct7 字段：指令[31:25] 共 7 位，只转交给 ALUControl 区分 add/sub、R 型/M 扩展

  // 原有 ALU 负责普通指令；CSR 位运算可以在 EX 直接由组合逻辑实现。
  val alu = Module(new ALU) // 例化 ALU 子模块：给它 func 编码和两个操作数，它组合算出 result
  val alu_ctrl = Module(new ALUControl) // 例化 ALU 控制器：看 opcode/funct3/funct7 查表输出 alu_funct 编码

  alu_ctrl.io.opcode := opcode // 把 opcode 送 ALUControl；:= 是硬件连线赋值
  alu_ctrl.io.funct3 := funct3 // 把 funct3 送 ALUControl，与 opcode 一起定运算种类
  alu_ctrl.io.funct7 := funct7 // 把 funct7 送 ALUControl，区分 add/sub、srl/sra 和乘除
  alu.io.func := alu_ctrl.io.alu_funct // ALUControl 的输出接 ALU 的功能选择口：本模块不自己译码运算种类，只转接
  // 选择普通 ALU 第一个操作数：PC 或者 rs1。
  alu.io.op1 := Mux( // Mux(条件, 真值, 假值) 二选一；=== 是硬件相等比较
    io.aluop1_source === ALUOp1Source.InstructionAddress, // 条件：ID 说操作数 1 选 PC（auipc/分支/jal）时为真
    io.instruction_address, // 真值：当前 PC，ALU 算 PC+立即数得 auipc 结果或跳转目标
    io.reg1_data, // 假值：rs1 寄存器值，普通运算/访存地址/jalr 用；行尾逗号是 Scala 允许的尾随逗号
  ) // op1 选择结束
  alu.io.op2 := Mux( // 选择 ALU 第二个操作数
    io.aluop2_source === ALUOp2Source.Immediate, // 条件：ID 说操作数 2 选立即数（除 R/M 型外都是）时为真
    io.immediate, // 真值：ID 扩展好的 32 位立即数
    io.reg2_data, // 假值：rs2 寄存器值，只有 R/M 型走这里
  ) // op2 选择结束
  // 该跳转判断结果会被 CLINT 读取，以确定硬件中断的恢复地址。
  io.if_jump_flag := opcode === Instructions.jal || // 跳转标志 = 是 jal（无条件跳）|| 下面两项；|| 是硬件或，任一成立就跳
    (opcode === Instructions.jalr) || // 或者是 jalr（无条件跳，目标在 rs1+立即数）
    (opcode === InstructionTypes.B) && MuxLookup( // 或者是分支类 && 分支条件成立；&& 优先级高于 ||，所以这一项整体是“分支且条件真”
      funct3, // 按 funct3 查表选比较方式
      false.B, // 默认值 false.B（Chisel 布尔常量假）：funct3 是 010/011 等非法分支编码时不跳
      IndexedSeq( // 六种分支条件表，比较的都是 rs1 与 rs2 的寄存器值
        InstructionsTypeB.beq -> (io.reg1_data === io.reg2_data), // beq(000)：两值相等则跳；=== 硬件相等比较
        InstructionsTypeB.bne -> (io.reg1_data =/= io.reg2_data), // bne(001)：两值不等则跳；=/= 是 Chisel 的硬件不等比较
        InstructionsTypeB.blt -> (io.reg1_data.asSInt < io.reg2_data.asSInt), // blt(100)：有符号小于；asSInt 把同一串位按补码有符号数解释，负数比正数小
        InstructionsTypeB.bge -> (io.reg1_data.asSInt >= io.reg2_data.asSInt), // bge(101)：有符号大于等于
        InstructionsTypeB.bltu -> (io.reg1_data.asUInt < io.reg2_data.asUInt), // bltu(110)：无符号小于；asUInt 按无符号解释，0xFFFFFFFF 是最大值而不是 -1
        InstructionsTypeB.bgeu -> (io.reg1_data.asUInt >= io.reg2_data.asUInt) // bgeu(111)：无符号大于等于
      ) // 分支条件表结束
    ) // MuxLookup 结束；注意 CSR 指令 opcode=0x73 三项都不命中，jump_flag=0，正常顺序执行
  io.if_jump_address := io.immediate + Mux(opcode === Instructions.jalr, io.reg1_data, io.instruction_address) // 跳转目标 = 立即数偏移 + 基址：jalr 基址是 rs1，其余（jal/分支）基址是 PC；与规范的差异：jalr 目标最低位应清零（& ~1），本实现没清，靠程序保证地址对齐
  // 普通算术结果照旧送往 MEM/WB，不要用 CSR 新值覆盖它。
  io.mem_alu_result := alu.io.result // ALU 结果直接输出；CSR 指令时 ALU 算的是什么无所谓，因为 WB 写回选的是 CSR 旧值、MEM 也不访存
  // 实验留白：CSRRW(I)新值=源操作数；CSRRS(I)=旧值|源；CSRRC(I)=旧值&~源。funct3 高位区分寄存器版与立即数版；zimm 取 instruction[19:15] 零扩展。
  // lab2(CLINTCSR) 标记：下面三步是 Lab2 要求补全的 CSR 新值计算

  // io.csr_reg_write_data:= <- 这是骨架里留白的输出口，下面 Step 3 正式驱动它（此行是注释，不是代码）

  // lab2(CLINTCSR) 补全区开始：Step 1 选源操作数 -> Step 2 按公式算新值 -> Step 3 驱动输出口

  // Step 1: select the CSR source operand 确定源操作数
  // 追问预备：为什么源操作数要先单独选出来？因为六种指令只有两种来源（rs1 值/zimm），
  // 先选好再套三种公式，比六条分支各写一遍来源更清楚，也不容易写错。
  val csr_operand = Mux( // 源操作数二选一，结果是 32 位信号 csr_operand，只在本模块内部用
    funct3(2), // 区分寄存器版本和立即数版本：funct3 最高位，1=立即数版(csrrwi/csrrsi/csrrci)，0=寄存器版(csrrw/csrrs/csrrc)；funct3(2) 是取单个位作 Bool 条件
    Cat(0.U(27.W), io.instruction(19, 15)), // 立即数版本，取 rs1 字段[19:15] 作 5 位 zimm，高位拼 27 个 0 零扩展到 32 位；Cat(高, 低) 拼接，27+5=32；零扩展因为 zimm 是位掩码，符号扩展会误置高位
    io.reg1_data // 寄存器版本，取 rs1 寄存器数据（已由寄存器堆读出，32 位原样使用）
  ) // 源操作数选择结束；注意非 CSR 指令时 funct3 可能是任何值，选出的 operand 无意义，后面 Step 3 会挡掉

  // Step 2: calculate the new CSR value
  // 三种公式（源操作数记作 src，CSR 当前值记作 old）：
  // 覆盖写 csrrw/csrrwi：new = src
  // 置位 csrrs/csrrsi：new = old | src （src 中为 1 的位变 1，其余位保持）
  // 清位 csrrc/csrrci：new = old & ~src （src 中为 1 的位变 0，其余位保持）
  // 追问预备：为什么清位是 old & ~src 而不是 old ^ src？异或会把本来是 0 的位翻成 1，
  // 清位要求“指定的位清 0、其他位不动”，只有与上取反掩码才对。
  // 追问预备：举例 mstatus=0x1880 想开中断（MIE=bit3）怎么做？csrrsi x0, mstatus, 8：
  // zimm=01000，new=0x1880|0x8=0x1888，MIE 置 1 且 MPIE(bit7) 等其他位不动。
  val csr_new_value = MuxLookup( // 根据 funct3 字段选择 CSR 操作类型，查表算新值（32 位组合信号）
    funct3, // 查找键：3 位 funct3，六种 CSR 运算各占一个编码
    io.csr_reg_read_data, // 默认值：funct3 不是六种之一（如 ecall 的 000）时新值=旧值；反正此时写使能为 0，等于不改，安全
    IndexedSeq( // 六条公式表：寄存器版和立即数版公式相同，差别只在 Step 1 的源操作数来源，所以成对出现
      InstructionsTypeCSR.csrrw  -> csr_operand, // csrrw 指令(001)，直接写入 csr_operand：new=src，旧值完全被覆盖（旧值只去 rd）
      InstructionsTypeCSR.csrrwi -> csr_operand, // csrrwi 指令(101)，直接写入 csr_operand：new=zimm 零扩展值，如 csrrwi x0, mtvec, 0 把 mtvec 清零

      InstructionsTypeCSR.csrrs  -> // csrrs 指令(010) 的公式在下一行（-> 后换行写表达式，Scala 允许）
        (io.csr_reg_read_data | csr_operand), // csrrs 指令，读取 CSR 寄存器数据与 csr_operand 按位或：new=old|src，只置位不清位
      InstructionsTypeCSR.csrrsi -> // csrrsi 指令(110) 的公式在下一行
        (io.csr_reg_read_data | csr_operand), // csrrsi 指令，读取 CSR 寄存器数据与 csr_operand 按位或：new=old|zimm，开中断常用

      InstructionsTypeCSR.csrrc  -> // csrrc 指令(011) 的公式在下一行
        (io.csr_reg_read_data & (~csr_operand)), // csrrc 指令，读取 CSR 寄存器数据与 csr_operand 按位与取反：new=old&~src；~ 是按位取反，& 是按位与
      InstructionsTypeCSR.csrrci -> // csrrci 指令(111) 的公式在下一行
        (io.csr_reg_read_data & (~csr_operand)) // csrrci 指令，读取 CSR 寄存器数据与 csr_operand 按位与取反：new=old&~zimm，关中断常用（如清 MIE 位）
    ) // 公式表结束；六种全覆盖，没有遗漏的 funct3 编码
  ) // MuxLookup 结束，csr_new_value 同拍算出，不等时钟沿

  // Step 3: drive the output 控制输出
  // 追问预备：这里为什么还要判 opcode？因为 funct3 在普通指令里也有意义
  //（如 addi 的 funct3=000、andi 的 funct3=111），不判 opcode 就会把普通指令
  // 误算出一个“CSR 新值”；虽然写使能那边也会挡，但输出口给确定值 0 更干净、好调试。
  io.csr_reg_write_data := Mux( // 把新值送到输出口，非 CSR 指令时输出 0
    opcode === Instructions.csr, // CSR 指令（opcode=1110011=0x73），写入计算出的新值；ecall/ebreak/mret 也命中，但 ID 的写使能为 0，不会真写
    csr_new_value, // 写入新值：Step 2 算出的结果，送 CSR 模块写口，时钟沿在使能有效时落盘
    0.U(Parameters.DataWidth) // 非 CSR 指令，写入 0：32 位全零确定值；写使能为 0 时此值被 CSR 模块忽略，不会清零任何 CSR
  ) // 输出驱动结束；至此 CSR 新值通路完成：旧值进 EX 算新值，新值出 EX 回 CSR，旧值另走 WB 进 rd

} // Execute 模块结束；全组合逻辑，本拍指令本拍出结果，状态更新（PC/寄存器/CSR）都在各自模块的时钟沿发生
