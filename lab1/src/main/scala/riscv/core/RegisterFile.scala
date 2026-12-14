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

// 寄存器堆：32 个通用寄存器，两个读口（rs1/rs2）加一个调试读口、一个写口。
// 读是组合逻辑、同周期出数据；写在时钟边沿生效。x0 恒为 0（见下）。
// 端口：一个写口（使能+地址+数据）、两个正常读口（rs1/rs2）、一个调试读口。
// 为什么两读一写：R 型指令要同时读两个源寄存器、写一个目的寄存器，
// 单周期内必须并行完成，所以读口要两个；写口一个就够（每周期至多写一个）。
// 读组合、写时序的配合：本周期读到的是旧值，写在边沿落盘，
// 下一周期指令读到的才是新值——单周期无流水，不需要转发旁路。
// 【问答】问：同一周期读写同一寄存器，读到新值还是旧值？
// 答：旧值。写要到时钟边沿才生效，读口组合输出的是边沿前的内容；
// 这正符合单周期语义：一条指令读的是它执行前架构状态。

package riscv.core

import chisel3._
import riscv.Parameters

// Registers 枚举按 x0~x31 顺序列 ABI 名字，顺序本身就是编号对应关系；
// 本文件硬件不使用它，留给软件/测试代码按名字引用寄存器。
// 寄存器 ABI 名字（zero=x0、ra=x1、sp=x2…），仅供引用，硬件按编号寻址
object Registers extends Enumeration {
  type Register = Value
  val zero,
  ra, sp, gp, tp,
  t0, t1, t2, fp,
  s1,
  a0, a1, a2, a3, a4, a5, a6, a7,
  s2, s3, s4, s5, s6, s7, s8, s9, s10, s11,
  t3, t4, t5, t6 = Value
}

// 端口位宽：地址 5 位（32 个寄存器），数据 32 位；调试口与正常读口同构。
class RegisterFile extends Module {
  val io = IO(new Bundle {
    // 写口三信号：使能与地址来自译码，数据来自写回模块的选择结果。
    // 两个读口地址来自译码切出的 rs1/rs2 字段，数据送 Execute/访存。
    val write_enable = Input(Bool())
    val write_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val write_data = Input(UInt(Parameters.DataWidth))

    val read_address1 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val read_address2 = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val read_data1 = Output(UInt(Parameters.DataWidth))
    val read_data2 = Output(UInt(Parameters.DataWidth))

    val debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  })
  // RegInit(VecInit(...)) 声明 32 个 32 位寄存器组成的向量，复位全 0；
  // 用寄存器阵列而非 SRAM，是因为要多读口组合读，FPGA 上即触发器堆。
  // 按下标 registers(addr) 读写，地址译码由 Chisel 自动生成选择逻辑。
  // 寄存器阵列，复位全 0
  val registers = RegInit(VecInit(Seq.fill(Parameters.PhysicalRegisters)(0.U(Parameters.DataWidth))))

  // x0 恒 0 是 RISC-V 硬性规定，很多指令靠它当零源/丢弃目的（如 NOP、lui）。
  // 双保险：写侧拦住写 x0，读侧再强制返回 0；即使阵列里 x0 被写脏
  // （理论上不会），读出来仍是 0。复位期间（reset 为真）不接受写，
  // 避免复位未结束时写入半成品数据。写只在使能且地址非 0 时发生，
  // 赋值在时钟边沿生效，这是本模块唯一的时序行为。
  // x0 恒 0 双保险：写 x0 直接忽略，三个读口读 x0 也强制返回 0
  when(!reset.asBool) {
    when(io.write_enable && io.write_address =/= 0.U) {
      registers(io.write_address) := io.write_data
    }
  }

  // 三个读口结构相同：地址为 0 返回 0，否则返回阵列对应项，组合输出。
  // 读口不设使能：地址一到数据即出，不需要的指令读出什么都无妨，
  // 省掉使能也让数据通路少一层选择逻辑。调试口同理，随时可读。
  // 读口不看写使能：本周期写入的值要到下一周期才读得到
  io.read_data1 := Mux(
    io.read_address1 === 0.U,
    0.U,
    registers(io.read_address1)
  )

  // 第二读口供 rs2：运算的第二操作数、分支比较、store 写数据都用它。
  io.read_data2 := Mux(
    io.read_address2 === 0.U,
    0.U,
    registers(io.read_address2)
  )

  // 调试读口独立于执行通路，验收时逐个读出寄存器检查结果靠它。
  io.debug_read_data := Mux(
    io.debug_read_address === 0.U,
    0.U,
    registers(io.debug_read_address)
  )
}
