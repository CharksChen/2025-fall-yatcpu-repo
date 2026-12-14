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

package board.verilator

import chisel3._
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}
import peripheral._
import riscv.{CPUBundle, Parameters}
import riscv.core.CPU

// Verilator 仿真顶层（lab2）：只包一颗 CPU，指令、内存总线、调试口与中断标志
// 全部引出，由外部 C++ 程序驱动；无 ROM、无外设。
// 时钟与复位是 Module 的隐含端口，由 C++ harness 直接驱动；
// 程序由 harness 装入其内存模型，中断也由 harness 注入模拟 Timer/UART 到期。
class Top extends Module {
  val io = IO(new CPUBundle)

  val cpu = Module(new CPU)
  // 两组调试口分别读通用寄存器与 CSR，只读、不扰执行
  cpu.io.regs_debug_read_address := io.regs_debug_read_address
  cpu.io.csr_regs_debug_read_address := io.csr_regs_debug_read_address
  io.csr_regs_debug_read_data := cpu.io.csr_regs_debug_read_data
  io.regs_debug_read_data := cpu.io.regs_debug_read_data

  // deviceSelect 引出，外部据此判断 CPU 在访问哪个设备（如拦截 UART 写）
  io.deviceSelect := cpu.io.deviceSelect

  // 取指与访存都由外部控制
  io.memory_bundle <> cpu.io.memory_bundle
  // instruction_valid 拉低时 CPU 不执行当前指令，harness 靠它控制取指节奏
  io.instruction_address := cpu.io.instruction_address
  cpu.io.instruction := io.instruction
  cpu.io.instruction_valid := io.instruction_valid

  cpu.io.interrupt_flag := io.interrupt_flag // 中断由外部注入：bit0=Timer、bit1=UART
}

object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/verilator"), Seq(ChiselGeneratorAnnotation(() =>
    new Top())))
}
