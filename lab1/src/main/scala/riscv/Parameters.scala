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

// 全局参数：位宽、寄存器个数、内存大小、入口地址等常量集中定义在这里，
// 各模块引用 Parameters.Xxx，避免魔数散落。XxxBits 是普通整数，
// XxxWidth 是 Chisel 的宽度类型（Bits.W），写端口宽度时用后者。

package riscv

import chisel3._
import chisel3.util._

object ImplementationType {
  val ThreeStage = 0
  val FiveStage = 1
}

// 位宽约定见文件头；下面按地址/指令/数据/寄存器/内存分组。
object Parameters {
  val AddrBits = 32
  val AddrWidth = AddrBits.W

  val InstructionBits = 32
  val InstructionWidth = InstructionBits.W
  val DataBits = 32
  val DataWidth = DataBits.W
  val ByteBits = 8
  val ByteWidth = ByteBits.W
  val WordSize = Math.ceil(DataBits / ByteBits).toInt

  val PhysicalRegisters = 32
  val PhysicalRegisterAddrBits = log2Up(PhysicalRegisters)
  val PhysicalRegisterAddrWidth = PhysicalRegisterAddrBits.W

  val CSRRegisterAddrBits = 12
  val CSRRegisterAddrWidth = CSRRegisterAddrBits.W

  val InterruptFlagBits = 32
  val InterruptFlagWidth = InterruptFlagBits.W

  val HoldStateBits = 3
  val StallStateWidth = HoldStateBits.W

  // 数据内存 32KB = 8192 个字
  val MemorySizeInBytes = 32768
  val MemorySizeInWords = MemorySizeInBytes / 4

  val EntryAddress = 0x1000.U(Parameters.AddrWidth) // 程序入口地址，PC 的复位值

  val MasterDeviceCount = 1
  val SlaveDeviceCount = 8 // 外设个数；地址高 3 位选设备（见 CPU.scala）
  val SlaveDeviceCountBits = log2Up(Parameters.SlaveDeviceCount)
}
