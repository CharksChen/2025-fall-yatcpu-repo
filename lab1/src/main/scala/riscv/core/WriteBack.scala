// Copyright 2022 Canbin Huang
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

// 写回阶段：按译码给的 regs_write_source 三选一，决定写回寄存器堆的数据——
// ALU 结果（运算类）、内存读出数据（load）、PC+4（jal/jalr 的返回地址）。

package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

class WriteBack extends Module {
  val io = IO(new Bundle() {
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val alu_result = Input(UInt(Parameters.DataWidth))
    val memory_read_data = Input(UInt(Parameters.DataWidth))
    val regs_write_source = Input(UInt(2.W))
    val regs_write_data = Output(UInt(Parameters.DataWidth))
  })


  // 编码：Memory=1 选内存数据，NextInstructionAddress=3 选 PC+4，其余（含 0）选 ALU 结果
  io.regs_write_data := MuxLookup(
    io.regs_write_source,
    io.alu_result,
    IndexedSeq(
      RegWriteSource.Memory -> io.memory_read_data,
      RegWriteSource.NextInstructionAddress -> (io.instruction_address + 4.U)
    )
  )
}
