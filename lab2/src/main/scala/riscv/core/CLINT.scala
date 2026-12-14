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
CLINT：纯组合逻辑的中断控制器（无寄存器），不是 Timer。
输入外设请求、当前指令/PC、EX 跳转结果与 CSR 状态；输出是否改道 PC 及要直写的 CSR 值。
与 CSR 经 CSRDirectAccessBundle 相连，状态读入、直写数据送出。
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
    // 外设送来的请求；有请求不等于 CPU 一定接纳，还要看 mstatus.MIE。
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
  // mstatus bit3 = MIE 全局使能；经 CSR 前递，本拍关 MIE 能立刻挡住硬件中断。
  val interrupt_enable = io.csr_bundle.mstatus(3)
  // 下一 PC：本指令跳转则取跳转目标，否则 PC+4；硬件中断时它就是返回地址。
  val instruction_address = Mux(
    io.jump_flag,
    io.jump_address,
    io.instruction_address + 4.U,
  )
  // 【重点】中断决策，优先级：硬件中断 > ecall/ebreak > mret > 默认。
  // when/elsewhen 自上而下匹配，第一个成立的分支决定全部输出。
  when(io.interrupt_flag =/= InterruptCode.None && interrupt_enable) {
    // 进 trap：mepc←下一 PC，mcause 最高位 1 表中断（7=定时器），
    // mstatus 中 MPIE←MIE、MIE←0，PC 改道 mtvec。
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
      // 异常不受 MIE 影响：mcause 最高位 0（11=ecall、3=ebreak），mstatus 处理同上；
      // ecall/ebreak 不跳转，故 mepc=PC+4（教学约定，标准应存 ecall 本身地址）。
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
    // 返回：PC←mepc、MIE←MPIE；MPIE 本身不变（教学约定，与测试期望一致）。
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
    // 默认：不直写 CSR、不改道 PC。
    io.csr_bundle.mstatus_write_data := io.csr_bundle.mstatus
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause
    io.csr_bundle.direct_write_enable := false.B
    io.interrupt_assert := false.B
    io.interrupt_handler_address := 0.U
    
  }
   
}
