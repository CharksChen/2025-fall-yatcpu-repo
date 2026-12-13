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
CLINT是组合逻辑中断控制器，不是Timer。读取外设请求/当前指令/PC/普通跳转结果和CSR状态，输出是否覆盖PC以及要写入的CSR状态。
*/
package riscv.core

import chisel3._
import chisel3.util.{Cat, MuxLookup}
import riscv.Parameters

// 输入中断类型编码（教学项目定义），不是mcause的完整编码。
object InterruptCode {
  val None = 0x0.U(8.W)
  val Timer0 = 0x1.U(8.W)
  val Ret = 0xFF.U(8.W)
}

object InterruptEntry {
  val Timer0 = 0x4.U(8.W)
}


// Bundle按CLINT视角定义信号方向；CSR侧用Flipped反转方向。
class CSRDirectAccessBundle extends Bundle {
  // 输入CSR有效状态，bit3用于判断全局中断是否允许。
  val mstatus = Input(UInt(Parameters.DataWidth))
  val mepc = Input(UInt(Parameters.DataWidth))
  val mcause = Input(UInt(Parameters.DataWidth))
  val mtvec = Input(UInt(Parameters.DataWidth))

  // trap或mret时准备写入的mstatus新值。
  val mstatus_write_data= Output(UInt(Parameters.DataWidth))
  val mepc_write_data= Output(UInt(Parameters.DataWidth))
  val mcause_write_data= Output(UInt(Parameters.DataWidth))

  val direct_write_enable = Output(Bool())
}

// Core Local Interrupt Controller
class CLINT extends Module {
  val io = IO(new Bundle {
    // Interrupt signals from peripherals
    // 外设送来的请求；请求存在并不保证CPU最终接纳中断。
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))

    val instruction = Input(UInt(Parameters.InstructionWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))

    // 当前指令执行跳转时，硬件中断的返回PC应选跳转目标而非PC+4。
    val jump_flag = Input(Bool())
    val jump_address = Input(UInt(Parameters.AddrWidth))

    val interrupt_handler_address = Output(UInt(Parameters.AddrWidth))
    // 通知IF下个周期选择interrupt_handler_address。
    val interrupt_assert = Output(Bool())

    val csr_bundle = new CSRDirectAccessBundle
  })
  // 读取MIE总中断使能位；本拍关闭MIE必须能及时阻止硬件中断。
  val interrupt_enable = io.csr_bundle.mstatus(3)
  // 局部instruction_address是正常执行完本指令后的下一PC；若跳转就取jump_address，否则PC+4。
  val instruction_address = Mux(
    io.jump_flag,
    io.jump_address,
    io.instruction_address + 4.U,
  )
  // 实验留白：分情况考虑硬件中断、ecall/ebreak、mret、默认输出；每条分支需完整驱动输出。实验规定ecall时mepc=PC+4，这是教学简化。
  //lab2(CLINTCSR)
  

  when(io.interrupt_flag =/= InterruptCode.None && interrupt_enable) {
        io.csr_bundle.mstatus_write_data := Cat(
          io.csr_bundle.mstatus(31, 8),
          io.csr_bundle.mstatus(3),
          io.csr_bundle.mstatus(6, 4),
          0.U(1.W),
          io.csr_bundle.mstatus(2, 0)
        )
    io.csr_bundle.mepc_write_data := instruction_address
    io.csr_bundle.mcause_write_data := Mux(io.interrupt_flag(0), 0x80000007L.U, 0x8000000BL.U)
    io.csr_bundle.direct_write_enable := true.B
    io.interrupt_assert := true.B
    io.interrupt_handler_address := io.csr_bundle.mtvec
  }
  .elsewhen(io.instruction === InstructionsEnv.ebreak || io.instruction === InstructionsEnv.ecall) {
        io.csr_bundle.mstatus_write_data := Cat(
        io.csr_bundle.mstatus(31, 8),
        io.csr_bundle.mstatus(3),
        io.csr_bundle.mstatus(6, 4),
        0.U(1.W),
        io.csr_bundle.mstatus(2, 0)
      )
      io.csr_bundle.mepc_write_data := instruction_address
      io.csr_bundle.mcause_write_data := Mux(
        io.instruction === InstructionsEnv.ecall,
        0x0000000BL.U,
        0x00000003L.U
       )
      io.csr_bundle.direct_write_enable := true.B
      io.interrupt_assert := true.B
      io.interrupt_handler_address := io.csr_bundle.mtvec
  }
  .elsewhen(io.instruction === InstructionsRet.mret) {
      io.csr_bundle.mstatus_write_data := Cat(
      io.csr_bundle.mstatus(31, 4),
      io.csr_bundle.mstatus(7),
      io.csr_bundle.mstatus(2, 0)
    )
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause
    io.csr_bundle.direct_write_enable := true.B
    io.interrupt_assert := true.B
    io.interrupt_handler_address := io.csr_bundle.mepc
  }.otherwise {
    io.csr_bundle.mstatus_write_data := io.csr_bundle.mstatus
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause
    io.csr_bundle.direct_write_enable := false.B
    io.interrupt_assert := false.B
    io.interrupt_handler_address := 0.U
    
  }
   
}
