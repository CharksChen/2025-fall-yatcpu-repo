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

package riscv.core

import chisel3._
import chisel3.util.MuxLookup
import riscv.Parameters

object InterruptCode {
  val None = 0x0.U(8.W)
  val Timer0 = 0x1.U(8.W)
  val Ret = 0xFF.U(8.W)
}

object InterruptEntry {
  val Timer0 = 0x4.U(8.W)
}


class CSRDirectAccessBundle extends Bundle {
  val mstatus = Input(UInt(Parameters.DataWidth))
  val mepc = Input(UInt(Parameters.DataWidth))
  val mcause = Input(UInt(Parameters.DataWidth))
  val mtvec = Input(UInt(Parameters.DataWidth))

  val mstatus_write_data= Output(UInt(Parameters.DataWidth))
  val mepc_write_data= Output(UInt(Parameters.DataWidth))
  val mcause_write_data= Output(UInt(Parameters.DataWidth))

  val direct_write_enable = Output(Bool())
}

// Core Local Interrupt Controller
class CLINT extends Module {
  val io = IO(new Bundle {
    // Interrupt signals from peripherals
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))//中断标志位

    val instruction = Input(UInt(Parameters.InstructionWidth))//CPU当前执行的指令
    val instruction_address = Input(UInt(Parameters.AddrWidth))//CPU当前执行的指令地址

    val jump_flag = Input(Bool())//CPU是否跳转
    val jump_address = Input(UInt(Parameters.AddrWidth))//CPU跳转的地址

    val interrupt_handler_address = Output(UInt(Parameters.AddrWidth))
    val interrupt_assert = Output(Bool())

    val csr_bundle = new CSRDirectAccessBundle//CSR寄存器直接访问接口
  })
  val interrupt_enable = io.csr_bundle.mstatus(3)//读取mstatus寄存器的第3位，表示全局中断使能
  val instruction_address = Mux(
    io.jump_flag,
    io.jump_address,
    io.instruction_address + 4.U,
  )
  //lab2(CLINTCSR)
  /*
  val interrupt_enable = io.csr_bundle.mstatus(3)//读取mstatus寄存器的第3位，表示全局中断使能

  when(io.interrupt_flag =/= InterruptStatus.None && interrupt_enable) {
    io.csr_bundle.mstatus_write_data := io.csr_bundle.mstatus //清除mstatus寄存器的第3位，表示全局中断禁止
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc //保存当前指令地址到mepc寄存器
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause //保存当前异常原因到mcause寄存器
    io.csr_bundle.direct_write_enable := false.B
    
    io.interrupt_assert := false.B
    io.interrupt_handler_address := 0.U //跳转到中断处理程序
  }
  .elsewhen(io.instruction === InstructionsEnv.ebreak || io.instruction === InstructionsEnv.ecall) {
    
  }
  .elsewhen(io.instruction === InstructionsRet.mret) {
    
  }.otherwise {
    
  }
   */
}
