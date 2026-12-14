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
// 输入：PC、ALU 结果、内存读出数据（已在访存模块完成扩展）、选择信号；
// 输出：regs_write_data，送寄存器堆写口。纯组合三选一，无状态。
// 为什么返回地址是 PC+4：jal/jalr 跳走后，ret 要回到下一条指令，
// 即当前 PC 加一条指令长度 4 字节；这个值写进 rd（通常是 ra=x1）。
// 本模块只选数据，不管写不写、写哪个——那是译码的 reg_write_enable/
// reg_write_address 的事；使能为假时这里选出什么都不会落盘。
// 【问答】问：load 的数据为什么不在这里扩展？答：扩展需要 funct3 和
// 字内偏移，那些信息在访存模块手里；到写回时数据已是完整的 32 位值。

package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// 端口：三个候选数据各 32 位，选择信号 2 位（编码见 InstructionDecode）。
class WriteBack extends Module {
  val io = IO(new Bundle() {
    // instruction_address 是当前指令的 PC，只为算返回地址 PC+4 而送入；
    // alu_result 供运算类与 lui/auipc，memory_read_data 供 load。
    val instruction_address = Input(UInt(Parameters.AddrWidth))
    val alu_result = Input(UInt(Parameters.DataWidth))
    val memory_read_data = Input(UInt(Parameters.DataWidth))
    val regs_write_source = Input(UInt(2.W))
    val regs_write_data = Output(UInt(Parameters.DataWidth))
  })


  // MuxLookup 查表：命中 Memory/NextInstructionAddress 两行选对应数据，
  // 未命中（含编码 0 和预留的 2）走默认值 ALU 结果——运算类指令最常见，
  // 让它当默认可使查表只列两个例外，逻辑更简洁。
  // PC+4 的加法在这里现算：只有 jal/jalr 用到，其余指令算了也不采用。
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
