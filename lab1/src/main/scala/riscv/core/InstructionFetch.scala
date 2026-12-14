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

// 取指阶段：维护 PC 寄存器，输出 instruction_address（=PC）去取指令，
// 把读回的 instruction_read_data 透传给译码；下一拍 PC 由 Execute 的
// 跳转反馈（jump_flag_id/jump_address_id）与 instruction_valid 共同决定。

package riscv.core

import chisel3._
import riscv.Parameters

// 入口地址别名，取自 Parameters.EntryAddress（0x1000）
object ProgramCounter {
  val EntryAddress = Parameters.EntryAddress
}



class InstructionFetch extends Module {
  val io = IO(new Bundle {
    val jump_flag_id = Input(Bool())
    val jump_address_id = Input(UInt(Parameters.AddrWidth))
    val instruction_read_data = Input(UInt(Parameters.DataWidth))
    val instruction_valid = Input(Bool())

    val instruction_address = Output(UInt(Parameters.AddrWidth))
    val instruction = Output(UInt(Parameters.InstructionWidth))
  })
  // pc 是本模块唯一寄存器，复位到入口地址 0x1000
  val pc = RegInit(ProgramCounter.EntryAddress)

  when(io.instruction_valid) {
    // 指令有效时直接透传读回的指令（组合逻辑）
    io.instruction := io.instruction_read_data
    // 【重点】lab1 补全：决定下一拍 PC——跳转则取 Execute 算出的目标地址，
    // 否则 PC+4（指令定长 4 字节、字节寻址）；反馈同周期到达，不多等一拍。
    when(io.jump_flag_id) {
     pc := io.jump_address_id
     }.otherwise {
     pc := pc + 4.U

     }  




  }.otherwise{
    pc := pc // 指令无效：PC 不动，等 instruction_valid
    io.instruction := 0x00000013.U // NOP（addi x0,x0,0），让译码收到无害指令
  }
  io.instruction_address := pc
}
