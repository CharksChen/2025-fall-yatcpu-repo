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
全局参数：位宽、寄存器数、内存大小、入口地址等常量，全工程共用。
SlaveDeviceCountBits 决定访存地址高位取几位做外设片选（见 CPU 的 deviceSelect）。
把位宽、容量、入口地址等“魔法数字”集中在一处，各模块引用同一份定义，
改参数时只改这里、连线位宽自动跟随，避免各文件写死数字对不上。
注意区分 Bits（整数个数）与 Width（Chisel 的.W 位宽类型）两种写法：
前者参与 Scala 层计算（如 log2Up），后者直接写在 UInt(...) 里。
验收问：为什么寄存器地址是 5 位、CSR 地址是 12 位？
答：通用寄存器只有 32 个，log2Up(32)=5；CSR 按 RISC-V 规范独立编址 12 位。
*/
package riscv

import chisel3._
import chisel3.util._

// 实现形态标记（单周期三段式/五级流水），供顶层选择实例化哪种 CPU；
// 本 lab 的 core 是单周期实现，这个常量本身不产生硬件。
object ImplementationType {
  val ThreeStage = 0
  val FiveStage = 1
}

// object 是单例对象：这里的 val 都是编译期常量，综合后不占寄存器，
// 只是生成电路时把数值嵌进位宽、初值和译码比较里。
object Parameters {
  // 地址与数据都是 32 位（RV32）：PC、访存地址、寄存器、立即数同宽，
  // 所以 ALU 结果既可当计算结果，也可直接当访存地址或跳转目标。
  val AddrBits = 32
  val AddrWidth = AddrBits.W

  // 指令固定 32 位（不支持 16 位压缩指令），故顺序执行时 PC 每次加 4；
  // ByteBits/WordSize 描述一个字含 4 个字节，访存的字节掩码宽度由此而来。
  val InstructionBits = 32
  val InstructionWidth = InstructionBits.W
  val DataBits = 32
  val DataWidth = DataBits.W
  val ByteBits = 8
  val ByteWidth = ByteBits.W
  val WordSize = Math.ceil(DataBits / ByteBits).toInt

  // 32 个通用寄存器 x0~x31；地址位宽用 log2Up 推导而非写死 5，
  // 保证改寄存器个数时读/写地址口宽度自动匹配。
  val PhysicalRegisters = 32
  val PhysicalRegisterAddrBits = log2Up(PhysicalRegisters)
  val PhysicalRegisterAddrWidth = PhysicalRegisterAddrBits.W

  // CSR 地址 12 位来自指令的 [31:20] 字段，与内存地址空间完全独立：
  // 0x300 是 mstatus 的 CSR 编号，不是内存地址 0x300。
  val CSRRegisterAddrBits = 12 // CSR 地址固定 12 位
  val CSRRegisterAddrWidth = CSRRegisterAddrBits.W

  // 中断请求向量 32 位，预留多个外设源；本 lab 实际只用 bit0（Timer），
  // CLINT 判断“非零”即有请求，其余位为以后扩展留的余地。
  val InterruptFlagBits = 32
  val InterruptFlagWidth = InterruptFlagBits.W

  // 流水线暂停状态的编码位宽，本单周期实现基本不用，为五级流水版本预留。
  val HoldStateBits = 3
  val StallStateWidth = HoldStateBits.W

  // 数据存储器 32 KiB = 8192 个 32 位字；访存地址超出此范围的高位
  // 被拿去做外设片选，所以 MMIO 地址（如 0x80000004）不会落进 RAM。
  val MemorySizeInBytes = 32768
  val MemorySizeInWords = MemorySizeInBytes / 4

  // 程序入口 0x1000：复位后 PC 从这里取第一条指令，链接脚本须把
  // 程序起始代码放到同一地址，两边不一致程序就跑不起来。
  val EntryAddress = 0x1000.U(Parameters.AddrWidth) // 复位后 PC 的初值

  // 总线主设备 1 个（只有 CPU 发起访存），从设备 8 个；
  // log2Up(8)=3，即地址最高 3 位做片选，每台从设备分到 1/8 地址空间。
  val MasterDeviceCount = 1
  val SlaveDeviceCount = 8
  val SlaveDeviceCountBits = log2Up(Parameters.SlaveDeviceCount)
}
