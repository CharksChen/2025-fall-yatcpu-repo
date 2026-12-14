// Copyright 2022 Howard Lau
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
CPU 的外部接口：取指、访存（memory_bundle）、中断请求输入与 debug 读口。
注意区分 interrupt_flag（外设提出的请求）与 CLINT 内部的 interrupt_assert（CPU 决定跳转）。
*/
package riscv

import chisel3._
import peripheral.RAMBundle

class CPUBundle extends Bundle {
  val instruction_address = Output(UInt(Parameters.AddrWidth))
  val instruction = Input(UInt(Parameters.DataWidth))
  val instruction_valid = Input(Bool())
  // 来自Timer/外部设备的中断请求位向量。
  val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))
  // CPU面向外部存储器和MMIO设备的访存接口，方向相对外设翻转。
  val memory_bundle = Flipped(new RAMBundle)
  // 访存地址高位译出的外设片选号，决定 memory_bundle 接到哪个从设备。
  val deviceSelect = Output(UInt(Parameters.SlaveDeviceCountBits.W))
  // debug 读口：供测试/板上显示观察通用寄存器与 CSR，不参与正常执行。
  val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
  val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
  val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
  val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
}
