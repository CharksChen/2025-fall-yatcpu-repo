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

// CPU 对外接口：instruction_address 输出当前 PC，instruction 输入取回的指令，
// instruction_valid 表示指令有效；memory_bundle 接数据内存/外设；
// deviceSelect 是地址高位译出的设备号；debug 口供上板/仿真查看寄存器。
// 这是 Bundle（接口定义）不是 Module（电路）：只声明信号名、方向和位宽，
// 不产生任何逻辑。方向以 CPU 为视角：Output 由 CPU 驱动，Input 由外部送入。
// 指令口与数据口分开（哈佛式接口）：取指和访存同周期进行、互不抢总线，
// 这是单周期 CPU 能在一拍内走完取指到写回的前提之一。
// 邻居连接：instruction_address/instruction/instruction_valid 接指令内存，
// memory_bundle/deviceSelect 接数据内存与外设译码，debug 口接测试/上板逻辑。
// 【问答】问：为什么 instruction_valid 是输入而不是 CPU 自己判断？
// 答：指令是否已就绪由外部存储决定；无效时取指模块冻结 PC 并注入 NOP。

package riscv

import chisel3._
import peripheral.RAMBundle

// 位宽全部取自 Parameters：地址/数据 32 位（RV32），寄存器地址 5 位（32 个）。
class CPUBundle extends Bundle {
  // 取指地址就是当前 PC，CPU 每个周期都把它送出去，外部据此回指令。
  val instruction_address = Output(UInt(Parameters.AddrWidth))
  // 外部按 instruction_address 读回的 32 位指令字，送进取指模块透传给译码。
  val instruction = Input(UInt(Parameters.DataWidth))
  val memory_bundle = Flipped(new RAMBundle) // Flipped：RAMBundle 以内存为视角定义，翻转后 CPU 侧驱动 address/write_*、接收 read_data
  // 指令有效握手：为假时 PC 不前进、译码收到 NOP，相当于整机暂停一拍。
  val instruction_valid = Input(Bool())
  // 数据地址高 3 位译出的设备号（8 个从设备）：0 号通常是数据内存，
  // 其余编号选外设；送往设备的地址会把这 3 位清零（见 CPU.scala 的 Cat）。
  val deviceSelect = Output(UInt(Parameters.SlaveDeviceCountBits.W))
  // 调试读口：外部给寄存器编号、读回其值，不参与正常执行、不影响数据通路。
  // 验收/仿真时可用它检查每条指令写回后寄存器堆的状态是否正确。
  val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
  val debug_read_data = Output(UInt(Parameters.DataWidth))
}
