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
单周期CPU顶层连线图的代码化表达：IF/ID/EX/MEM/WB沿用Lab1；CSR保存状态，CLINT根据请求决定陷入/返回PC。重点跟踪CSR旧值与新值分别流向何处。
接口就是 CPUBundle：取指口、访存口、中断请求输入、两路 debug 读口。
本文件不含任何逻辑运算，纯粹是实例化九个子模块并把信号连起来；
看懂连线就看懂了数据通路：指令从 IF 进来，ID 出控制，EX 算结果，
MEM 访存，WB 选数据写回寄存器堆，PC 与寄存器在时钟沿更新——单周期。
Lab2 新增两条线：CSR 旧值分发给 EX（算新值）与 WB（写回 rd），
CLINT 与 CSR 直连并把改道命令送回 IF，其余连线与 Lab1 相同。
验收问：一条 CSR 指令在一拍里经历了什么？
答：ID 译出 CSR 地址，CSR 读出旧值，EX 算新值，WB 把旧值写回 rd，
时钟沿新值提交进 CSR；同拍 CLINT 看到的是前递后的新状态。
*/
package riscv.core

import chisel3._
import chisel3.util.Cat
import riscv.{CPUBundle, Parameters}

// 顶层模块：io 是对外接口，下面先实例化子模块、再逐组连线；
// Chisel 里 := 是硬件连线而非赋值语句，写顺序不代表执行顺序，
// 所有组合通路在同一拍内并行传播，寄存器在时钟沿统一更新。
class CPU extends Module {
  val io = IO(new CPUBundle)

  // 五个经典阶段模块加寄存器堆：regs 存 x0~x31，inst_fetch 管 PC，
  // id 译码出控制信号，ex 计算与判跳转，mem 访存，wb 选写回数据。
  // 单周期下它们不是流水线级间寄存器隔开的，而是同一拍串起来的组合链。
  // 普通寄存器堆x0..x31，保存程序计算结果；与CSR独立。
  val regs = Module(new RegisterFile)
  val inst_fetch = Module(new InstructionFetch)
  val id = Module(new InstructionDecode)
  val ex = Module(new Execute)
  val mem = Module(new MemoryAccess)
  val wb = Module(new WriteBack)
  // Lab2 新增：csr_regs 保存 mstatus/mtvec/mepc/mcause 等控制状态，
  // clint 是纯组合决策模块，根据请求与 CSR 状态决定陷入/返回。
  // 新增控制状态寄存器组；CLINT是中断决策模块。
  val csr_regs = Module(new CSR)
  val clint = Module(new CLINT)

  // debug 读口直通：外部给地址，寄存器堆/CSR 组合回数据，
  // 只供测试与板上观察，不参与指令执行，断开也不影响功能。
  io.regs_debug_read_data := regs.io.debug_read_data
  io.csr_regs_debug_read_data := csr_regs.io.debug_reg_read_data
  regs.io.debug_read_address := io.regs_debug_read_address
  csr_regs.io.debug_reg_read_address := io.csr_regs_debug_read_address

  // deviceSelect 取访存地址最高 3 位（SlaveDeviceCountBits=3）：
  // 8 台从设备各占 1/8 地址空间，顶层据此把访存请求路由给 RAM/Timer 等。
  // 例：0x80000004 最高 3 位是 100，选中的就是挂在该片区的 Timer。
  // 访存地址最高 3 位译码为外设片选号（8 个从设备），Timer 等 MMIO 靠它选中。
  io.deviceSelect := mem.io.memory_bundle.address(Parameters.AddrBits - 1, Parameters.AddrBits - Parameters.SlaveDeviceCountBits)

  // IF 的输入分三组：EX 的普通跳转结果、CLINT 的改道命令、外部指令字；
  // 优先级在 IF 内部排（CLINT 最高），这里只负责把信号送到。
  // instruction_address 输出当前 PC 给外部指令存储器取指。
  // 普通跳转来自EX；CLINT的陷入/返回跳转在IF中优先级更高。
  inst_fetch.io.jump_address_id := ex.io.if_jump_address
  inst_fetch.io.jump_flag_id := ex.io.if_jump_flag
  inst_fetch.io.interrupt_assert := clint.io.interrupt_assert
  inst_fetch.io.interrupt_handler_address := clint.io.interrupt_handler_address
  inst_fetch.io.instruction_valid := io.instruction_valid
  inst_fetch.io.instruction_read_data := io.instruction
  io.instruction_address := inst_fetch.io.instruction_address

  // 寄存器堆连线：写使能/写地址来自 ID（译码决定写不写、写哪个 rd），
  // 写数据来自 WB（已选好的那一路），两个读地址来自 ID 切出的 rs1/rs2；
  // 读数据组合直出给 EX 和 MEM，写在时钟沿生效，下一条指令才读到新值。
  // 通用寄存器写回：ID决定写不写/写到哪里；WB选择实际写入的数据。
  regs.io.write_enable := id.io.reg_write_enable
  regs.io.write_address := id.io.reg_write_address
  regs.io.write_data := wb.io.regs_write_data
  regs.io.read_address1 := id.io.regs_reg1_read_address
  regs.io.read_address2 := id.io.regs_reg2_read_address


  // 同一条指令字扇出到三处：ID 译控制信号，EX 切字段算结果/判跳转，
  // CLINT 整字匹配识别 ecall/ebreak/mret——三处看的是同一拍的同一指令。
  // 当前指令同时用于ID生成控制、EX计算结果和CLINT判断特殊环境指令。
  id.io.instruction := inst_fetch.io.instruction

  // <> 是双向束连接：CSR 状态读出给 CLINT、CLINT 直写数据送回 CSR，
  // 一行把 CSRDirectAccessBundle 的全部信号按方向对接好，省去逐根连线；
  // 前提是两侧束定义一致，CSR 侧用 Flipped 把方向翻过来与 CLINT 对上。
  // <>连接一整个双向接口：CLINT能读取CSR状态，并通过高优先级通路更新关键CSR。
  csr_regs.io.clint_access_bundle <> clint.io.csr_bundle
  // CSR 普通通路：读地址与写地址同为 ID 译出的 12 位 CSR 编号
  // （读旧值和写新值针对同一个 CSR），写数据是 EX 算好的新值，
  // 写使能由 ID 按 funct3 决定；直写通路冲突时 CLINT 优先（见 CSR.scala）。
  csr_regs.io.reg_read_address_id := id.io.csr_reg_address
  // CSR指令的普通写通路：ID给地址/写使能，EX给新值。
  csr_regs.io.reg_write_data_ex := ex.io.csr_reg_write_data
  csr_regs.io.reg_write_address_id := id.io.csr_reg_address
  csr_regs.io.reg_write_enable_id := id.io.csr_reg_write_enable

  // EX 的输入：指令字（切 opcode/funct3）、当前 PC（算分支目标/auipc）、
  // rs1/rs2 读数、ID 拼好的立即数、两个操作数来源选择信号；
  // ID 只给“选哪路”的控制，真正的数据选择在 EX 内部完成。
  ex.io.instruction := inst_fetch.io.instruction
  ex.io.instruction_address := inst_fetch.io.instruction_address
  ex.io.reg1_data := regs.io.read_data1
  ex.io.reg2_data := regs.io.read_data2
  ex.io.immediate := id.io.ex_immediate
  ex.io.aluop1_source := id.io.ex_aluop1_source
  ex.io.aluop2_source := id.io.ex_aluop2_source
  // CSR 旧值一分二：给 EX 与源操作数做置位/清位算新值，
  // 给 WB 写回 rd；这正是 csrrs/csrrc 读-改-写语义的连线体现。
  // 旧CSR值被EX用于计算新值，同时被WB用于写回rd。
  ex.io.csr_reg_read_data := csr_regs.io.reg_read_data

  // MEM 的输入：ALU 结果作访存地址（基址+偏移已算好），rs2 读数作
  // store 的待写数据，读写使能来自 ID，funct3 直接从指令切出
  // 决定 lb/lh/lw 或 sb/sh/sw 的宽度与扩展方式。
  mem.io.alu_result := ex.io.mem_alu_result
  mem.io.reg2_data := regs.io.read_data2
  mem.io.memory_read_enable := id.io.memory_read_enable
  mem.io.memory_write_enable := id.io.memory_write_enable
  mem.io.funct3 := inst_fetch.io.instruction(14, 12)

  // 送出 CPU 前把地址最高 3 位清零：片选信息已单独走 deviceSelect，
  // 从设备只看片内偏移——Timer 因此只看到 0x4/0x8 而非 0x80000004。
  // write_enable/write_data/write_strobe 原样转发，read_data 由外部送回 MEM。
  // 地址高位已用于片选，送外设前清零，Timer 只看到 0x4/0x8 等偏移。
  io.memory_bundle.address := Cat(0.U(Parameters.SlaveDeviceCountBits.W),mem.io.memory_bundle.address(Parameters.AddrBits - 1 - Parameters.SlaveDeviceCountBits, 0))
  io.memory_bundle.write_enable := mem.io.memory_bundle.write_enable
  io.memory_bundle.write_data := mem.io.memory_bundle.write_data
  io.memory_bundle.write_strobe := mem.io.memory_bundle.write_strobe
  mem.io.memory_bundle.read_data := io.memory_bundle.read_data

  // WB 的四路候选在此汇齐：PC（算 PC+4 返回地址）、ALU 结果、
  // MEM 读数、CSR 旧值；选哪路听 ID 的 wb_reg_write_source，
  // 选出的数据经 regs.io.write_data 写回 rd，闭合数据通路。
  wb.io.instruction_address := inst_fetch.io.instruction_address
  wb.io.alu_result := ex.io.mem_alu_result
  wb.io.memory_read_data := mem.io.wb_memory_read_data
  wb.io.regs_write_source := id.io.wb_reg_write_source
  wb.io.csr_read_data := csr_regs.io.reg_read_data // CSR 旧值经 WB 写回 rd

  // CLINT 的输入：当前指令与 PC（识别 ecall/mret、算返回地址）、
  // 外部中断请求、EX 跳转结果（定 mepc）；输出 assert 与目标地址
  // 已在上面连回 IF，CSR 状态经直连束交换，至此控制流闭环。
  // CLINT读取指令/PC/跳转信息/外设请求，并生成interrupt_assert。
  clint.io.instruction := inst_fetch.io.instruction
  clint.io.instruction_address := inst_fetch.io.instruction_address
  clint.io.interrupt_flag := io.interrupt_flag
  clint.io.jump_flag := ex.io.if_jump_flag
  clint.io.jump_address := ex.io.if_jump_address

}
