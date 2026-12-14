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
// 这样分工是因为两种用法不同：Scala 侧算个数/下标/循环范围需要普通整数，
// Chisel 侧声明 UInt 宽度需要 Width 类型；混用会在 elaboration 时报错。
// 本文件只有常量、没有电路；改这里一处，全 CPU 的位宽随之统一变化，
// 但注意很多地方（如指令字段切片）仍按 RV32 写死，改位宽并不等于换架构。
// 【问答】问：AddrBits 和 AddrWidth 有什么区别？
// 答：前者是整数 32，可参与 log2Up 等计算；后者是 32.W，专供 UInt(.) 用。

package riscv

import chisel3._
import chisel3.util._

// 实现类型编号：三级流水 / 五级流水的预留开关，lab1 单周期实现未使用它，
// 留给后续流水线版本在顶层选择实现方式时引用。
object ImplementationType {
  val ThreeStage = 0
  val FiveStage = 1
}

// 位宽约定见文件头；下面按地址/指令/数据/寄存器/内存分组。
// 全局参数本体。下面每组常量的顺序是：地址、指令/数据、寄存器、CSR、
// 中断与停顿状态、内存容量、入口地址、总线设备数。
object Parameters {
  // 地址 32 位：PC、访存地址都是 32 位，寻址空间 4GB（实际内存远小于此）。
  val AddrBits = 32
  val AddrWidth = AddrBits.W

  // 指令定长 32 位（RV32I 基本指令集），所以顺序取指时 PC 每次加 4 字节。
  // 数据通路同为 32 位：寄存器、ALU、内存字宽一致，中间不需截断/扩展。
  val InstructionBits = 32
  val InstructionWidth = InstructionBits.W
  val DataBits = 32
  val DataWidth = DataBits.W
  // 字节 8 位是最小访存单位；lb/sb 只动一个字节，靠 write_strobe 选字节道。
  val ByteBits = 8
  val ByteWidth = ByteBits.W
  // 一个字含几个字节：32/8=4。访存模块用它生成 4 位字节掩码、算字内偏移位数。
  val WordSize = Math.ceil(DataBits / ByteBits).toInt

  // 通用寄存器 32 个（x0~x31），编号需 log2Up(32)=5 位，正好是 rs1/rs2/rd 字段宽。
  // 用 log2Up 推导而不是写死 5，是为了让地址位宽随寄存器个数自动匹配。
  val PhysicalRegisters = 32
  val PhysicalRegisterAddrBits = log2Up(PhysicalRegisters)
  val PhysicalRegisterAddrWidth = PhysicalRegisterAddrBits.W

  // CSR 地址 12 位是 RISC-V 规范定的（指令[31:20]），lab1 未用、lab2 的 CSR 堆用。
  val CSRRegisterAddrBits = 12
  val CSRRegisterAddrWidth = CSRRegisterAddrBits.W

  // 中断标志位宽，lab2 的 CLINT/CSR 中断逻辑使用；lab1 仅预留定义。
  val InterruptFlagBits = 32
  val InterruptFlagWidth = InterruptFlagBits.W

  // 停顿（stall/hold）状态编码位宽，流水线版本用；单周期 lab1 无停顿状态机。
  val HoldStateBits = 3
  val StallStateWidth = HoldStateBits.W

  // 内存容量按字节给、再换算成字数，RAM 阵列按字组织时用后者定深度。
  // 数据内存 32KB = 8192 个字
  val MemorySizeInBytes = 32768
  val MemorySizeInWords = MemorySizeInBytes / 4

  // 入口不用 0x0 而用 0x1000：低地址区留给外设/保留区，测试程序从 0x1000 装载，
  // PC 复位到这里，第一条指令就从此处取。写成 .U(AddrWidth) 是带宽度的硬件常量。
  val EntryAddress = 0x1000.U(Parameters.AddrWidth) // 程序入口地址，PC 的复位值

  // 总线主设备 1 个（就是 CPU 本身）；从设备 8 个，地址高 3 位做设备选择，
  // 因此每个设备的地址窗口是 2^29 字节，窗口内地址再由设备自己译码。
  val MasterDeviceCount = 1
  val SlaveDeviceCount = 8 // 外设个数；地址高 3 位选设备（见 CPU.scala）
  val SlaveDeviceCountBits = log2Up(Parameters.SlaveDeviceCount)
}
