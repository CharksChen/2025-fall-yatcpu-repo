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

// Verilator 仿真顶层：只包一颗 CPU，指令、内存总线与调试口全部引出，
// 由外部 C++ 程序驱动；无 ROM、无外设。
class Top extends Module {
  val io = IO(new CPUBundle)

  val cpu = Module(new CPU)
  cpu.io.debug_read_address := io.debug_read_address
  io.debug_read_data := cpu.io.debug_read_data

  // deviceSelect 引出，外部据此判断 CPU 在访问哪个设备（如拦截 UART 写）
  io.deviceSelect := cpu.io.deviceSelect

  // 取指与访存都由外部控制
  io.memory_bundle <> cpu.io.memory_bundle
  io.instruction_address := cpu.io.instruction_address
  cpu.io.instruction := io.instruction
  cpu.io.instruction_valid := io.instruction_valid
}

object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/verilator"), Seq(ChiselGeneratorAnnotation(() =>
    new Top())))
}
