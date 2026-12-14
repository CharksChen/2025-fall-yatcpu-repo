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
CSR 寄存器组：独立编址的控制状态寄存器，与普通 x0..x31 无关。
数据流：读旧值给 EX/WB → EX 算新值 → 本拍新状态前递给 CLINT → CLINT 直写或普通写提交。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters


// CSR 地址（12 位）：mstatus 全局中断使能、mie 局部使能、mtvec 处理入口、
// mepc 返回 PC、mcause 陷阱原因、cycle 周期计数（只读）。
object CSRRegister {
  val MSTATUS = 0x300.U(Parameters.CSRRegisterAddrWidth)
  val MIE = 0x304.U(Parameters.CSRRegisterAddrWidth)
  val MTVEC = 0x305.U(Parameters.CSRRegisterAddrWidth)
  val MSCRATCH = 0x340.U(Parameters.CSRRegisterAddrWidth)
  val MEPC = 0x341.U(Parameters.CSRRegisterAddrWidth)
  val MCAUSE = 0x342.U(Parameters.CSRRegisterAddrWidth)
  val CycleL = 0xc00.U(Parameters.CSRRegisterAddrWidth)
  val CycleH = 0xc80.U(Parameters.CSRRegisterAddrWidth)
}

class CSR extends Module {
  val io = IO(new Bundle {
    val reg_read_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val reg_write_enable_id= Input(Bool())
    val reg_write_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val reg_write_data_ex= Input(UInt(Parameters.DataWidth))
    val debug_reg_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))

    val debug_reg_read_data = Output(UInt(Parameters.DataWidth))
    val reg_read_data = Output(UInt(Parameters.DataWidth))

    // Flipped：方向与 CLINT 侧相反——状态读出是输出、直写数据是输入。
    val clint_access_bundle = Flipped(new CSRDirectAccessBundle)
  })

  // mstatus bit3=MIE（全局中断使能），bit7=MPIE（保存进 trap 前的 MIE）。
  val mstatus = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mie = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mtvec = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mscratch = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mepc = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mcause = RegInit(UInt(Parameters.DataWidth), 0.U)
  // 64 位周期计数器，cycle/cycleh 分别读低/高 32 位。
  val cycles = RegInit(UInt(64.W), 0.U)
  val regLUT =
    IndexedSeq(
      CSRRegister.MSTATUS -> mstatus,
      CSRRegister.MIE -> mie,
      CSRRegister.MTVEC -> mtvec,
      CSRRegister.MSCRATCH -> mscratch,
      CSRRegister.MEPC -> mepc,
      CSRRegister.MCAUSE -> mcause,
      CSRRegister.CycleL -> cycles(31, 0),
      CSRRegister.CycleH -> cycles(63, 32),
    )
  cycles := cycles + 1.U

  // 组合读：普通读口给 EX/WB 取旧值，debug 口供测试观察；未实现地址读 0。
  io.reg_read_data := MuxLookup(io.reg_read_address_id, 0.U, regLUT)
  io.debug_reg_read_data := MuxLookup(io.debug_reg_read_address, 0.U,regLUT)

  // 【重点】本拍状态前递：CSR 指令本拍写某寄存器时，CLINT 看到 EX 算出的新值而非
  // 寄存器旧值——如本拍清 MIE 能立刻阻止硬件中断，不必等下一拍寄存器更新。

  io.clint_access_bundle.mstatus := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MSTATUS),
    io.reg_write_data_ex,
    mstatus
  )

  io.clint_access_bundle.mtvec := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MTVEC),
    io.reg_write_data_ex,
    mtvec
  )

  io.clint_access_bundle.mcause := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MCAUSE),
    io.reg_write_data_ex,
    mcause
  )

  io.clint_access_bundle.mepc := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MEPC),
    io.reg_write_data_ex,
    mepc
  )
  
  

  // 【重点】两条写通路：CLINT 直写优先，trap/mret 时同拍改 mstatus/mepc/mcause；
  // 普通 CSR 指令写这三个寄存器只在 CLINT 不直写时生效（when/elsewhen 互斥）。
  when(io.clint_access_bundle.direct_write_enable) {
    mstatus := io.clint_access_bundle.mstatus_write_data
    mepc := io.clint_access_bundle.mepc_write_data
    mcause := io.clint_access_bundle.mcause_write_data
  }.elsewhen(io.reg_write_enable_id) {
    when(io.reg_write_address_id === CSRRegister.MSTATUS) {
      mstatus := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MEPC) {
      mepc := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MCAUSE) {
      mcause := io.reg_write_data_ex
    }
  }

  // mie/mtvec/mscratch 不在 CLINT 直写范围内，单独走普通写通路。
  when(io.reg_write_enable_id) {
    when(io.reg_write_address_id === CSRRegister.MIE) {
      mie := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MTVEC){
      mtvec := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MSCRATCH) {
      mscratch := io.reg_write_data_ex
    }
  }


}
