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
CPU.scala —— 单周期 CPU 顶层连线，Lab2 版
角色：本文件不做任何计算，只做“接线”：把 IF/ID/EX/MEM/WB 五个阶段模块、
通用寄存器堆、Lab2 新增的 CSR 寄存器组和 CLINT 中断控制器例化出来，
再逐根把输出口接到输入口。单周期意味着一条指令在一个时钟周期内
流过全部阶段：IF 取指令 -> ID 译码发控制信号 -> 寄存器堆读数 -> EX 计算
-> MEM 访存 -> WB 选写回数据 -> 时钟沿时 PC/通用寄存器/CSR 一起更新。
阶段之间没有流水线寄存器，所以这里全是组合连线，信号同拍贯穿。
输入（大白话，来自 CPUBundle）：外部指令存储器送来的指令和有效标志；
外设（Timer/UART）送来的中断请求位向量 interrupt_flag；
外部数据存储器/MMIO 送回的读数据；调试读地址（测试用）。
输出（大白话）：要取的指令地址 PC；访存地址/写数据/写使能/字节掩码；
deviceSelect 设备选择（地址高 3 位，告诉板级顶层这次访存找哪个外设）；
调试读数据（测试用）。
与邻居的连接：向上接板级 Top（指令 ROM、数据 RAM、Timer 等 MMIO 设备）；
向下包含全部核心子模块。Lab2 新增两条关键通路：
1) CSR 通路：ID 给 CSR 地址和写使能，EX 给新值，CSR 旧值同时喂 EX（算新值）
和 WB（写回 rd）；
2) 中断通路：外设请求进 CLINT，CLINT 结合 CSR 状态（经 <> 双向束）和
EX 跳转结果做决策，输出 interrupt_assert 覆盖 IF 的下一 PC，
并经同一束直写 mstatus/mepc/mcause。
Lab2 相对 Lab1 新增：csr_regs 与 clint 两个模块例化、CSR 相关全部连线、
CLINT 相关全部连线、IF 的中断输入连线、WB 的 CSR 旧值输入、
调试口拆成通用寄存器和 CSR 两套（Lab1 只有一套 debug 口）。
单周期 CPU 顶层连线图的代码化表达：IF/ID/EX/MEM/WB 沿用 Lab1；CSR 保存状态，
CLINT 根据请求决定陷入/返回 PC。重点跟踪 CSR 旧值与新值分别流向何处。
可能的验收问题：
问1：CSR 旧值一根线为什么同时接 EX 和 WB？
答：一条 CSR 指令同拍做两件事：EX 要用旧值算新值（置位/清位），WB 要把旧值写回 rd；同一信号扇出到两个输入口即可，组合逻辑无冲突。
问2：<> 和:= 有什么区别？为什么 CSR 与 CLINT 之间用 <>？
答：:= 是单向连线（一根信号）；<> 是整束双向连接，Bundle 里既有 CLINT 读 CSR 状态的输入、又有 CLINT 直写 CSR 的输出，方向逐根自动对接，省得一根根写且不易接反。
问3：deviceSelect 和访存地址高位清零是怎么回事？
答：地址高 3 位（SlaveDeviceCountBits=3，共 8 个设备槽）译码选设备，如 0x80000004 高 3 位=100 选 Timer；送给设备的地址把高 3 位清零，设备只看内部偏移 0x4。CSR 地址不在这套里，CSR 独立编址不走访存总线。
问4：中断跳转和普通跳转同时发生谁优先？
答：CLINT 的中断跳转优先。IF 内部先判 interrupt_assert 再判普通 jump_flag，本文件只是把两组信号都接进 IF，优先级在 IF 里实现。
*/
package riscv.core // 包名：核心模块都在 riscv.core 包，子模块类名可直接引用

import chisel3._ // Chisel 核心：Module、IO、:=、<> 整束连接等
import chisel3.util.Cat // 只导入 Cat 拼接工具：访存地址高位清零重组时用
import riscv.{CPUBundle, Parameters} // CPUBundle 是 CPU 对外端口定义（在 riscv 包），Parameters 是全局位宽参数

class CPU extends Module { // CPU 顶层模块定义
  val io = IO(new CPUBundle) // 对外端口：指令地址/指令输入/中断请求/访存束/设备选择/两套调试口，方向在 CPUBundle 里定义

  // 普通寄存器堆 x0..x31，保存程序计算结果；与 CSR 独立。
  val regs = Module(new RegisterFile) // 例化通用寄存器堆：两个读口、一个写口、一个调试读口；x0 恒为 0
  val inst_fetch = Module(new InstructionFetch) // 例化取指模块 IF：内部有 PC 寄存器（RegInit 复位到入口 0x1000），决定下一 PC
  val id = Module(new InstructionDecode) // 例化译码器 ID：指令 -> 控制信号，纯组合逻辑
  val ex = Module(new Execute) // 例化执行模块 EX：ALU 计算、跳转判断、CSR 新值计算，纯组合逻辑
  val mem = Module(new MemoryAccess) // 例化访存模块 MEM：load 数据扩展、store 字节掩码，纯组合逻辑
  val wb = Module(new WriteBack) // 例化写回模块 WB：四选一挑出写回 rd 的数据，纯组合逻辑
  // 新增控制状态寄存器组；CLINT 是中断决策模块。
  val csr_regs = Module(new CSR) // 例化 CSR 寄存器组（Lab2 新增）：mstatus/mie/mtvec/mscratch/mepc/mcause/cycles，状态在时钟沿更新
  val clint = Module(new CLINT) // 例化 CLINT 中断控制器（Lab2 新增）：组合决策硬件中断/ecall/ebreak/mret，输出是否覆盖 PC

  io.regs_debug_read_data := regs.io.debug_read_data // 调试通路：寄存器堆调试读出的数据送到 CPU 对外口，供测试检查 x 寄存器；方向是子模块输出 -> CPU 输出
  io.csr_regs_debug_read_data := csr_regs.io.debug_reg_read_data // 调试通路（Lab2 新增）：CSR 调试读出的数据送对外口，供测试检查 mstatus/mepc 等
  regs.io.debug_read_address := io.regs_debug_read_address // 调试通路：外部给的通用寄存器调试读地址（5 位）送进寄存器堆；方向是 CPU 输入 -> 子模块输入
  csr_regs.io.debug_reg_read_address := io.csr_regs_debug_read_address // 调试通路（Lab2 新增）：外部给的 CSR 调试读地址（12 位）送进 CSR 模块

  // 根据访存地址高位选择哪个外设，便于之后实现 Timer 的 MMIO。
  io.deviceSelect := mem.io.memory_bundle.address(Parameters.AddrBits - 1, Parameters.AddrBits - Parameters.SlaveDeviceCountBits) // 取访存地址最高 3 位[31:29] 作设备选择（AddrBits=32、SlaveDeviceCountBits=3，8 个设备槽）；如 Timer 地址 0x80000004 高 3 位=100b=4，板级顶层据此把访存路由给 Timer；注意读的是 MEM 输出的完整地址，不是下面清零后的地址

  // 普通跳转来自 EX；CLINT 的陷入/返回跳转在 IF 中优先级更高。
  inst_fetch.io.jump_address_id := ex.io.if_jump_address // 普通跳转目标地址：EX 算出 -> IF；名字带 _id 是历史命名，实际来源是 EX
  inst_fetch.io.jump_flag_id := ex.io.if_jump_flag // 普通跳转标志：EX 判断 -> IF；为 1 且无中断覆盖时下一 PC 取上面的目标地址
  inst_fetch.io.interrupt_assert := clint.io.interrupt_assert // 中断跳转标志（Lab2 新增）：CLINT 决策 -> IF；为 1 时下一 PC 强制取中断处理/返回地址，压过普通跳转
  inst_fetch.io.interrupt_handler_address := clint.io.interrupt_handler_address // 中断跳转目标（Lab2 新增）：CLINT 给出 -> IF；陷入时是 mtvec，mret 时是 mepc
  inst_fetch.io.instruction_valid := io.instruction_valid // 指令有效标志：外部指令存储器 -> IF；无效时 IF 保持 PC 并输出 nop 机器码，防止执行垃圾指令
  inst_fetch.io.instruction_read_data := io.instruction // 指令数据：外部指令存储器按 PC 读出的 32 位指令 -> IF，再由 IF 转发给 ID/EX/CLINT
  io.instruction_address := inst_fetch.io.instruction_address // 当前 PC：IF 输出 -> CPU 对外口，外部指令存储器按此地址取下一条指令

  // 通用寄存器写回：ID 决定写不写/写到哪里；WB 选择实际写入的数据。
  regs.io.write_enable := id.io.reg_write_enable // 写使能：ID 译码决定本指令写不写 rd -> 寄存器堆写口；时钟沿时生效
  regs.io.write_address := id.io.reg_write_address // 写地址：ID 给的 rd 编号[11:7] -> 寄存器堆写口；写 x0 会被寄存器堆丢弃
  regs.io.write_data := wb.io.regs_write_data // 写数据：WB 四选一挑好的值（ALU 结果/访存数据/CSR 旧值/PC+4）-> 寄存器堆写口
  regs.io.read_address1 := id.io.regs_reg1_read_address // 读地址 1：ID 给的 rs1 编号（lui 时为 0）-> 寄存器堆读口 1，组合读出 rs1 值
  regs.io.read_address2 := id.io.regs_reg2_read_address // 读地址 2：ID 给的 rs2 编号 -> 寄存器堆读口 2，组合读出 rs2 值


  // 当前指令同时用于 ID 生成控制、EX 计算结果和 CLINT 判断特殊环境指令。
  id.io.instruction := inst_fetch.io.instruction // 当前指令：IF -> ID 译码；同一指令下面还扇出给 EX 和 CLINT，三处看的是同一条

  // <> 连接一整个双向接口：CLINT 能读取 CSR 状态，并通过高优先级通路更新关键 CSR。
  csr_regs.io.clint_access_bundle <> clint.io.csr_bundle // 整束双向连接（Lab2 新增）：CSR 侧端口是 Flipped 的（方向与 CLINT 侧相反），<> 逐根自动对接——mstatus/mtvec/mepc/mcause 状态从 CSR 流向 CLINT（且是含本拍前递的最新值），mstatus/mepc/mcause 直写数据和直写使能从 CLINT 流回 CSR；Flipped 就是把 Bundle 里每个端口方向翻转
  csr_regs.io.reg_read_address_id := id.io.csr_reg_address // CSR 读地址（Lab2 新增）：ID 从指令[31:20] 切出的 12 位 CSR 地址 -> CSR 模块读口；ID 端口声明 32 位、CSR 端口 12 位，连线取低 12 位（高位本就是零扩展的 0）
  // CSR 指令的普通写通路：ID 给地址/写使能，EX 给新值。
  csr_regs.io.reg_write_data_ex := ex.io.csr_reg_write_data // CSR 写数据（Lab2 新增）：EX 算出的新值 -> CSR 模块写口；这是“新值回 CSR”那条线，与旧值去 rd 的线分开
  csr_regs.io.reg_write_address_id := id.io.csr_reg_address // CSR 写地址（Lab2 新增）：与读地址同一根 ID 输出扇出——一条 CSR 指令读写的本来就是同一个 CSR
  csr_regs.io.reg_write_enable_id := id.io.csr_reg_write_enable // CSR 写使能（Lab2 新增）：ID 判断是六种 CSR 指令才为 1 -> CSR 模块；时钟沿时且 CLINT 未直写时落盘

  ex.io.instruction := inst_fetch.io.instruction // 当前指令：IF -> EX，EX 切 opcode/funct3 做跳转判断和 CSR 公式选择
  ex.io.instruction_address := inst_fetch.io.instruction_address // 当前 PC：IF -> EX，算 PC+偏移（auipc/分支/jal 目标）用
  ex.io.reg1_data := regs.io.read_data1 // rs1 值：寄存器堆读口 1 -> EX，作 ALU 操作数候选、分支比较、jalr 基址、CSR 寄存器版源操作数
  ex.io.reg2_data := regs.io.read_data2 // rs2 值：寄存器堆读口 2 -> EX，作 ALU 操作数候选和分支比较；store 写数据不走 EX，下面直连 MEM
  ex.io.immediate := id.io.ex_immediate // 立即数：ID 拼好扩展的 32 位立即数 -> EX；CSR 的 zimm 不走这根线，EX 自己从指令切
  ex.io.aluop1_source := id.io.ex_aluop1_source // ALU 操作数 1 选择信号：ID -> EX（0=rs1，1=PC）
  ex.io.aluop2_source := id.io.ex_aluop2_source // ALU 操作数 2 选择信号：ID -> EX（0=rs2，1=立即数）
  // 旧 CSR 值被 EX 用于计算新值，同时被 WB 用于写回 rd。
  ex.io.csr_reg_read_data := csr_regs.io.reg_read_data // CSR 旧值（Lab2 新增）：CSR 模块组合读出 -> EX，置位/清位公式的 old；同一信号下面还扇出给 WB 写回 rd

  mem.io.alu_result := ex.io.mem_alu_result // 访存地址来源：EX 的 ALU 结果（load/store 时是 rs1+偏移算出的有效地址）-> MEM
  mem.io.reg2_data := regs.io.read_data2 // store 写数据来源：rs2 值从寄存器堆直连 MEM（不经 EX），MEM 按 sb/sh/sw 截取移位
  mem.io.memory_read_enable := id.io.memory_read_enable // 读内存使能：ID（load 类为 1）-> MEM，决定做 load 扩展
  mem.io.memory_write_enable := id.io.memory_write_enable // 写内存使能：ID（store 类为 1）-> MEM，决定产生写使能和字节掩码
  mem.io.funct3 := inst_fetch.io.instruction(14, 12) // funct3：直接从指令切[14:12] -> MEM，区分 lb/lh/lw/lbu/lhu 和 sb/sh/sw；不经 ID 转手

  io.memory_bundle.address := Cat(0.U(Parameters.SlaveDeviceCountBits.W),mem.io.memory_bundle.address(Parameters.AddrBits - 1 - Parameters.SlaveDeviceCountBits, 0)) // 访存地址送出 CPU：把 MEM 地址高 3 位清零、保留低 29 位，Cat(3 位 0, 低 29 位) 拼回 32 位；设备选择已由 deviceSelect 单独送出，设备只看内部偏移（如 Timer 的 0x4/0x8）；memory_bundle 在 CPUBundle 里是 Flipped 的，所以这里 address 是 CPU 的输出方向
  io.memory_bundle.write_enable := mem.io.memory_bundle.write_enable // 访存写使能：MEM -> CPU 对外口，告诉外部 RAM/MMIO 设备本拍要写
  io.memory_bundle.write_data := mem.io.memory_bundle.write_data // 访存写数据：MEM 已按 sb/sh/sw 移位对齐的 32 位数据 -> 对外口
  io.memory_bundle.write_strobe := mem.io.memory_bundle.write_strobe // 字节写掩码：MEM 给的 4 位逐字节选通 -> 对外口，设备只写被选通的字节道
  mem.io.memory_bundle.read_data := io.memory_bundle.read_data // 访存读数据：外部 RAM/MMIO 返回的 32 位字 -> MEM 做 load 扩展；方向与上面几根相反，因为 RAMBundle 按设备视角定义、CPU 侧 Flipped 后 read_data 变输入

  wb.io.instruction_address := inst_fetch.io.instruction_address // 当前 PC：IF -> WB，WB 内部算 PC+4 作 jal/jalr 的返回地址候选
  wb.io.alu_result := ex.io.mem_alu_result // ALU 结果：EX -> WB，普通运算的写回候选（与送 MEM 的是同一信号扇出）
  wb.io.memory_read_data := mem.io.wb_memory_read_data // 访存读数据：MEM 扩展好的 load 结果 -> WB，load 类的写回候选
  wb.io.regs_write_source := id.io.wb_reg_write_source // 写回来源编码：ID -> WB，2 位编码四选一（00=ALU，01=内存，10=CSR 旧值，11=PC+4）
  wb.io.csr_read_data := csr_regs.io.reg_read_data // CSR 旧值（Lab2 新增）：CSR 模块 -> WB，CSR 指令时被选中写回 rd；与喂 EX 的是同一信号扇出，两条线同源不同去向

  // CLINT 读取指令/PC/跳转信息/外设请求，并生成 interrupt_assert。
  clint.io.instruction := inst_fetch.io.instruction // 当前指令（Lab2 新增）：IF -> CLINT，CLINT 整条匹配识别 ecall(0x00000073)/ebreak(0x00100073)/mret(0x30200073)
  clint.io.instruction_address := inst_fetch.io.instruction_address // 当前 PC（Lab2 新增）：IF -> CLINT，算陷入时 mepc 存的下一 PC（PC+4 或跳转目标）
  clint.io.interrupt_flag := io.interrupt_flag // 外设中断请求（Lab2 新增）：CPU 对外输入 -> CLINT，位向量 bit0=Timer、bit1=UART；有请求还要看 mstatus.MIE(bit3) 才响应
  clint.io.jump_flag := ex.io.if_jump_flag // 普通跳转标志（Lab2 新增）：EX -> CLINT，当前指令跳转时 mepc 应存跳转目标而非 PC+4
  clint.io.jump_address := ex.io.if_jump_address // 普通跳转目标（Lab2 新增）：EX -> CLINT，与上一根成对，作 mepc 的候选值

} // CPU 顶层结束；本文件无寄存器无计算，全部状态在子模块里（PC、通用寄存器堆、CSR 组）
