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

// 单周期 CPU 顶层：把取指、译码、执行、访存、写回和寄存器堆连成一条数据通路，
// 一条指令在一个周期内走完全程。外部接口见 CPUBundle（指令口 + 数据内存口）。
// 数据流：PC 取指令 → 译码出控制信号 → Execute 运算并判跳转 → 访存 → 写回寄存器堆。
// 本文件不含任何运算逻辑，只有实例化和连线：每个模块干什么看各自文件，
// 这里要讲清的是信号从哪来、到哪去。连线按数据流顺序分组排列。
// 单周期时序：周期内组合逻辑一路算到底（取指→译码→执行→访存→写回选择），
// 周期末时钟边沿，PC 和寄存器堆同时更新，下一周期执行下一条指令。
// 没有流水线寄存器，所以没有数据冒险/转发问题；代价是时钟周期必须
// 长到容纳最慢指令（load）的全程延迟，这是单周期设计的固有权衡。
// 【问答】问：Execute 的跳转反馈接回取指，会不会形成组合环路？
// 答：不会，PC 是寄存器，环路被 PC 的时钟边沿截断，反馈决定的是下一拍的值。

package riscv.core

import chisel3._
import chisel3.util.Cat
import riscv.{CPUBundle, Parameters}

// 顶层端口就是 CPUBundle：指令口、数据内存口、设备选择、调试口。
class CPU extends Module {
  val io = IO(new CPUBundle)

  // 实例化六个子模块：寄存器堆、取指、译码、执行、访存、写回。
  // Module(...) 是 Chisel 的实例化语法，之后用 模块名.io.端口名 连线。
  // 注意 ALU/ALUControl 不在这里实例化，它们封装在 Execute 内部。
  val regs = Module(new RegisterFile)
  val inst_fetch = Module(new InstructionFetch)
  val id = Module(new InstructionDecode)
  val ex = Module(new Execute)
  val mem = Module(new MemoryAccess)
  val wb = Module(new WriteBack)


  // 先处理设备选择：访存地址来自 Execute 的 ALU 结果、经访存模块透传，
  // 这里切出最高 3 位（[31:29]）作为设备号，SlaveDeviceCountBits=3。
  // 地址高 3 位是设备号：单独输出 deviceSelect，送往内存的地址把这 3 位清零（见下方 Cat）
  io.deviceSelect := mem.io.memory_bundle.address(Parameters.AddrBits - 1, Parameters.AddrBits - Parameters.SlaveDeviceCountBits)

  // 取指组接线：跳转标志/目标来自 Execute（同周期算出），指令与有效信号
  // 来自外部指令内存，PC 作为 instruction_address 送出取下一条指令。
  // 这组线构成数据通路的“回边”：本周期指令的执行结果决定下周期取哪条。
  // 跳转反馈：Execute 算出是否跳转/目标地址，取指模块据此更新 PC
  inst_fetch.io.jump_address_id := ex.io.if_jump_address
  inst_fetch.io.jump_flag_id := ex.io.if_jump_flag
  inst_fetch.io.instruction_valid := io.instruction_valid
  inst_fetch.io.instruction_read_data := io.instruction
  io.instruction_address := inst_fetch.io.instruction_address

  // 寄存器堆组接线：读地址由译码从指令字段切出（rs1/rs2），读数据喂给
  // Execute（两路）和访存（rs2 作 store 写数据）；写口三信号分属译码与写回，
  // 因为“写不写、写哪个”是指令属性，“写什么”要等执行/访存结果出来。
  // 寄存器堆：写使能/写地址来自译码，写数据来自写回，两个读地址来自译码
  regs.io.write_enable := id.io.reg_write_enable
  regs.io.write_address := id.io.reg_write_address
  regs.io.write_data := wb.io.regs_write_data
  regs.io.read_address1 := id.io.regs_reg1_read_address
  regs.io.read_address2 := id.io.regs_reg2_read_address

  // 调试口只是把外部地址转给寄存器堆的第三读口、把数据转回来。
  // 调试读口直通寄存器堆，不参与正常执行
  regs.io.debug_read_address := io.debug_read_address
  io.debug_read_data := regs.io.debug_read_data

  // 译码组接线：输入只有取指透传的指令字；它的输出散布在下面各组里。
  // 译码只吃一条指令，全部控制信号由它组合生成
  id.io.instruction := inst_fetch.io.instruction

  // lab1(cpu)
  // 以下 7 根线是 lab1 要求补全的连线：把 Execute 模块的 7 个输入接到正确的来源。
  // 补完后 Execute 的每个输入都有了驱动——Chisel 里输入悬空编译会报错，所以
  // 漏接任何一根线都过不了编译；按数据通路图分三组记：指令与 PC 来自取指模块，
  // 两个源操作数来自寄存器堆，立即数与两个选择信号来自译码模块。
   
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
  // 【重点】这七根线是 lab1 要补全的接线，验收必问，逐根说清来源：
  // ① instruction：Execute 要自己切 opcode/funct3/funct7 选运算、判跳转，
  //    所以整条指令也要送一份过去，不能只靠译码的控制信号。
  // ② instruction_address（PC）：auipc/jal/B 型要算 PC+立即数，op1 可能选它。
  // ③④ reg1_data/reg2_data：寄存器堆两读口的数据，运算与分支比较的原料。
  // ⑤ immediate：译码拼好的符号扩展立即数，op2 多数情况选它。
  // ⑥⑦ aluop1/aluop2_source：译码给的来源选择信号，告诉 Execute 的
  //    两个 Mux 各选哪边；选错一根，整类指令的操作数就全错。
  // 【问答】问：为什么 Execute 还需要 instruction，译码不是已经译过了？
  // 答：译码只产生控制信号；选 ALU 运算和判分支条件还要 opcode/funct 字段，
  // 这部分逻辑放在 Execute 内部，所以指令字要原样送过去。
  // 【重点】lab1 补全：Execute 的 7 个输入分三组接——指令+PC 来自取指，
  // rs1/rs2 数据来自寄存器堆，立即数+两个操作数来源信号来自译码。
  ex.io.instruction         := inst_fetch.io.instruction
  ex.io.instruction_address := inst_fetch.io.instruction_address
  ex.io.reg1_data           := regs.io.read_data1
  ex.io.reg2_data           := regs.io.read_data2
  ex.io.immediate           := id.io.ex_immediate
  ex.io.aluop1_source       := id.io.ex_aluop1_source
  ex.io.aluop2_source       := id.io.ex_aluop2_source
  // lab1(cpu) end
  



  // 访存组接线：alu_result 是 Execute 算出的有效地址（rs1+偏移），
  // reg2_data 是 store 要写的数据（load 时不用），使能来自译码，
  // funct3 直接从指令[14:12] 切——它决定 lb/lh/lw 或 sb/sh/sw 的宽度。
  // 注意 funct3 不经译码转手，顶层直接切字段送访存，省一根译码输出。
  // 访存输入：地址=ALU 结果，写数据=rs2，读写使能来自译码，funct3 决定宽度与扩展
  mem.io.alu_result := ex.io.mem_alu_result
  mem.io.reg2_data := regs.io.read_data2
  mem.io.memory_read_enable := id.io.memory_read_enable
  mem.io.memory_write_enable := id.io.memory_write_enable
  mem.io.funct3 := inst_fetch.io.instruction(14, 12)


  // 内存口组接线：Cat(0, 低29位) 把设备号三位清零后送出，设备只看
  // 自己窗口内的偏移；write_enable/data/strobe 原样转发访存模块的输出，
  // read_data 反向送回访存模块做字节选择与扩展。
  // 为什么清零而不是原样送：设备内部地址空间从 0 开始编址，
  // 高位是总线译码用的，留着会让设备把地址算到窗口之外。
  // 送内存的地址清掉高 3 位设备号，设备号已由 deviceSelect 单独给出
  io.memory_bundle.address := Cat(0.U(Parameters.SlaveDeviceCountBits.W),mem.io.memory_bundle.address(Parameters.AddrBits - 1 - Parameters.SlaveDeviceCountBits, 0))
  io.memory_bundle.write_enable := mem.io.memory_bundle.write_enable
  io.memory_bundle.write_data := mem.io.memory_bundle.write_data
  io.memory_bundle.write_strobe := mem.io.memory_bundle.write_strobe
  mem.io.memory_bundle.read_data := io.memory_bundle.read_data

  // 写回组接线：PC 供 jal/jalr 算返回地址 PC+4，ALU 结果供运算类指令，
  // 内存数据供 load；选哪个由译码的 wb_reg_write_source 决定，
  // 选出的 regs_write_data 在上面已接到寄存器堆写口，闭合数据通路。
  // 写回：三个候选数据（PC/ALU 结果/内存数据）+ 译码给的选择信号
  wb.io.instruction_address := inst_fetch.io.instruction_address
  wb.io.alu_result := ex.io.mem_alu_result
  wb.io.memory_read_data := mem.io.wb_memory_read_data
  wb.io.regs_write_source := id.io.wb_reg_write_source
}
