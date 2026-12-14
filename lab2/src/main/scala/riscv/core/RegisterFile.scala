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
RegisterFile：32 个 32 位通用寄存器 x0~x31，两读一写，另有一路调试读口。
读为组合逻辑（当周期出数），写在时钟沿生效；x0 恒为 0，写入被丢弃。
地址 5 位，与 12 位编址的 CSR 寄存器组是两套东西。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// ABI 寄存器名，枚举顺序即寄存器编号（zero=x0、ra=x1、sp=x2……）。
object Registers extends Enumeration {
  type Register = Value
  val zero,
  ra, sp, gp, tp,
  t0, t1, t2, fp,
  s1,
  a0, a1, a2, a3, a4, a5, a6, a7,
  s2, s3, s4, s5, s6, s7, s8, s9, s10, s11,
  t3, t4, t5, t6 = Value
}

class RegisterFile extends Module {
  val io = IO(new Bundle {
    val write_enable = Input(Bool())
    val write_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val write_data = Input(UInt(Parameters.DataWidth))

    val read_address1 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val read_address2 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val read_data1 = Output(UInt(Parameters.DataWidth))
    val read_data2 = Output(UInt(Parameters.DataWidth))

    val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  })
  // 32个32位寄存器，复位为0；写在时钟沿生效。
  val registers = RegInit(VecInit(Seq.fill(Parameters.PhysicalRegisters)(0.U(Parameters.DataWidth))))

  // 写使能有效、写地址非 x0、且不在复位期间，才在时钟沿更新。
  when(!reset.asBool) {
    when(io.write_enable && io.write_address =/= 0.U) {
      registers(io.write_address) := io.write_data
    }
  }

  // rs1组合读口；读x0直接返回0。
  io.read_data1 := Mux(
    io.read_address1 === 0.U,
    0.U,
    registers(io.read_address1)
  )

  // rs2组合读口，与rs1可同时独立读取。
  io.read_data2 := Mux(
    io.read_address2 === 0.U,
    0.U,
    registers(io.read_address2)
  )

  io.debug_read_data := Mux(
    io.debug_read_address === 0.U,
    0.U,
    registers(io.debug_read_address)
  )
  // 下面注释掉的是带写直通（同周期写后读直接转发新值）的版本，现未启用：
  // 当前读口在同周期读到的是写之前的旧值，单周期下下一条指令才读，够用。
//  io.read_data1 := MuxCase(
//    registers(io.read_address1),
//    IndexedSeq(
//      (io.read_address1 === 0.U) -> 0.U,
//      (io.read_address1 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.read_data2 := MuxCase(
//    registers(io.read_address2),
//    IndexedSeq(
//      (io.read_address2 === 0.U) -> 0.U,
//      (io.read_address2 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.debug_read_data := MuxCase(
//    registers(io.debug_read_address),
//    IndexedSeq(
//      (io.debug_read_address === 0.U) -> 0.U,
//      (io.debug_read_address === io.write_address && io.write_enable) -> io.write_data
//    )
//  )

}
