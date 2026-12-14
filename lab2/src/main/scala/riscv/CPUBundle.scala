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
输入：instruction/instruction_valid 来自指令存储器，interrupt_flag 来自外设，
memory_bundle.read_data 来自被选中的从设备；输出：取指地址、访存请求与片选号。
顶层（board）负责按 deviceSelect 把 memory_bundle 路由到 RAM、Timer 等从设备，
并把 Timer 的 signal_interrupt 汇入 interrupt_flag，所以本接口不直接出现 Timer。
验收问：interrupt_flag 和 interrupt_assert 有何区别？
答：前者是外设的请求（可能被 mstatus.MIE 屏蔽），后者是 CLINT 接纳后
命令取指模块改道 PC 的决定信号，两者不在同一层。
*/
package riscv

import chisel3._
import peripheral.RAMBundle

// Bundle 只是把一束信号打包成一个接口类型，本身不含任何逻辑或寄存器；
// CPU 用它声明 io，顶层连线时方向以 CPU 视角为准（Output 即 CPU 发出）。
class CPUBundle extends Bundle {
  // 取指口：CPU 送出当前 PC，外部指令存储器组合地回送该地址的指令字；
  // instruction_valid 表示回送数据可信，无效时取指模块冻结 PC 并喂 NOP。
  val instruction_address = Output(UInt(Parameters.AddrWidth))
  val instruction = Input(UInt(Parameters.DataWidth))
  val instruction_valid = Input(Bool())
  // 中断请求是位向量而非单根线：每一位代表一个外设源，Timer 占 bit0；
  // CLINT 只判断“是否非零”并据 bit0 区分定时器/其他来源写 mcause。
  // 来自Timer/外部设备的中断请求位向量。
  val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))
  // Flipped 把 RAMBundle 的方向整体翻转：对从设备是输入的地址/写数据，
  // 对 CPU 就成了输出；read_data 则反过来由从设备送回 CPU。
  // CPU面向外部存储器和MMIO设备的访存接口，方向相对外设翻转。
  val memory_bundle = Flipped(new RAMBundle)
  // 片选号与 memory_bundle.address 配合使用：高位决定“找谁”，
  // 清掉高位后的低位地址决定“找它内部的哪个寄存器/单元”（如 Timer 偏移）。
  // 访存地址高位译出的外设片选号，决定 memory_bundle 接到哪个从设备。
  val deviceSelect = Output(UInt(Parameters.SlaveDeviceCountBits.W))
  // 两路 debug 读口互相独立：通用寄存器用 5 位地址，CSR 用 12 位地址；
  // 它们是组合读、只观察不改变状态，删掉也不影响程序执行。
  // debug 读口：供测试/板上显示观察通用寄存器与 CSR，不参与正常执行。
  val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
  val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
  val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
  val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
}
