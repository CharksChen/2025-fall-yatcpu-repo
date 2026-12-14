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
RegisterFile：32 个 32 位通用寄存器 x0~x31，两读一写，另有一路调试读口。
读为组合逻辑（当周期出数），写在时钟沿生效；x0 恒为 0，写入被丢弃。
地址 5 位，与 12 位编址的 CSR 寄存器组是两套东西。
接口：两路读地址入、两路读数据出，一路写使能/地址/数据入，另加 debug 读口。
邻居：读地址来自 ID 切出的 rs1/rs2，读数据去 EX（运算/比较）与 MEM（store 数据）；
写控制来自 ID、写数据来自 WB，debug 口直通 CPU 对外接口供测试观察。
读组合、写时序：本拍读到的是旧值，时钟沿写入后下一条指令才读到新值，
单周期下每条指令独占一拍，不存在流水线的读后写冒险，所以够用。
验收问：为什么需要两读一写？
答：R 型指令一拍内要同时读 rs1/rs2 两个源、写回一个 rd，
少一路读口就得拆成两拍，单周期设计不允许。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters

// ABI 名字与编号对应表：zero=x0 恒零，ra=x1 返回地址，sp=x2 栈指针，
// a0~a7 传参/返回值，s0~s11 被调用者保存，t0~t6 临时寄存器；
// 枚举顺序即编号，汇编与调试时按名字认寄存器，硬件只认编号。
// ABI 寄存器名，枚举顺序即寄存器编号（zero=x0、ra=x1、sp=x2……）。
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

// 本体是一个 32 项寄存器向量加三路组合读口（rs1/rs2/debug 共用同一存储）；
// 没有译码逻辑，地址直接作向量下标，硬件上是 32 个寄存器加多路选择。
class RegisterFile extends Module {
  val io = IO(new Bundle {
    // 写口三信号缺一不可：使能决定写不写，地址决定写哪个，
    // 数据是 WB 选好的最终值；读口地址与数据成对，debug 口独立一路。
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
  // RegInit 向量：32 个 32 位寄存器复位全 0，程序启动时寄存器状态确定；
  // x0 虽然也占一项存储，但读写都被特殊处理、永远读出 0。
  // 32个32位寄存器，复位为0；写在时钟沿生效。
  val registers = RegInit(VecInit(Seq.fill(Parameters.PhysicalRegisters)(0.U(Parameters.DataWidth))))

  // 写条件三重把关：非复位、写使能有效、目标不是 x0；
  // 写 x0 被丢弃是规范要求——x0 恒零是很多指令的隐含前提
  // （如 mv 用 addi rd,rs,0、nop 写 x0），破坏它全程序都会错。
  // 赋值在时钟沿生效：本拍读口看到的仍是写之前的值。
  // 写使能有效、写地址非 x0、且不在复位期间，才在时钟沿更新。
  when(!reset.asBool) {
    when(io.write_enable && io.write_address =/= 0.U) {
      registers(io.write_address) := io.write_data
    }
  }

  // rs1 读口组合直出并对 x0 特判返回 0：双保险保证 x0 恒零，
  // 即使存储项被意外改动也读不出来；两读口结构相同、互不干扰，
  // rs1 与 rs2 可以是同一寄存器，两路同时读出同值。
  // rs1组合读口；读x0直接返回0。
  io.read_data1 := Mux(
    io.read_address1 === 0.U,
    0.U,
    registers(io.read_address1)
  )

  // rs2 读数据除 EX 运算外还去 MEM 作 store 源数据，
  // 所以 store 指令的 rs2 读口同样在本拍组合出数。
  // rs2组合读口，与rs1可同时独立读取。
  io.read_data2 := Mux(
    io.read_address2 === 0.U,
    0.U,
    registers(io.read_address2)
  )

  // debug 读口与功能读口同构：组合读、x0 返回 0，
  // 测试靠它在任意拍观察任意寄存器，不必等程序自己把值存出来。
  io.debug_read_data := Mux(
    io.debug_read_address === 0.U,
    0.U,
    registers(io.debug_read_address)
  )
  // 文件末尾注释掉的是写直通（bypass）版本：同拍写后读直接转发新数据。
  // 单周期不需要它，因为下一条指令下一拍才读、那时新值已提交；
  // 五级流水才需要前递解决冒险，这里保留作对照、不要启用，
  // 启用会改变读口时序语义且与现有测试期望不符。
  // 下面注释掉的是带写直通（同周期写后读直接转发新值）的版本，现未启用：
  // 当前读口在同周期读到的是写之前的旧值，单周期下下一条指令才读，够用。
//  io.read_data1 := MuxCase(
//    registers(io.read_address1),
//    IndexedSeq(
//      (io.read_address1 === 0.U) -> 0.U,
//      (io.read_address1 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.read_data2 := MuxCase(
//    registers(io.read_address2),
//    IndexedSeq(
//      (io.read_address2 === 0.U) -> 0.U,
//      (io.read_address2 === io.write_address && io.write_enable) -> io.write_data
//    )
//  )
//
//  io.debug_read_data := MuxCase(
//    registers(io.debug_read_address),
//    IndexedSeq(
//      (io.debug_read_address === 0.U) -> 0.U,
//      (io.debug_read_address === io.write_address && io.write_enable) -> io.write_data
//    )
//  )

}
