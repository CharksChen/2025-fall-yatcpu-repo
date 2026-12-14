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
RAMBundle统一描述普通RAM和Timer等MMIO的访问端口；write_strobe为按字节写掩码，32位字对应4位。
*/
package peripheral

import chisel3._
import chisel3.util._
import riscv.Parameters

// RAMBundle以设备为视角定义输入/输出，CPU侧会Flipped反转方向。
// 全工程统一的访存接口：CPU 经总线仲裁与地址译码后，用同一套信号访问 Memory、
// 字符缓冲、UART、Timer 等从设备；address 为字节地址（MMIO 设备只看低位偏移）。
// write_strobe 是 4 位字节掩码，sb/sh 靠它只写目标字节；write_enable 为写事务标志。
// read_data 的时序随从设备而异：RAM 是同步读（下一拍有效），MMIO 多为组合读。
class RAMBundle extends Bundle {
  val address = Input(UInt(Parameters.AddrWidth))
  val write_data = Input(UInt(Parameters.DataWidth))
  val write_enable = Input(Bool())
  val write_strobe = Input(Vec(Parameters.WordSize, Bool()))
  val read_data = Output(UInt(Parameters.DataWidth))
}
// The purpose of this module is to help the synthesis tool recognize
// our memory as a Block RAM template
// 带第二读口的同步 RAM，专供字符缓冲：CPU 口读写、debug 口供扫描取字，互不抢占。
// SyncReadMem 加字节 lane 的写法是综合工具识别 Block RAM 的模板，可映射到片上 BRAM。
// 容量 capacity 以 32 位字为单位，地址进来是字节地址、内部右移 2 转字地址。
class BlockRAM(capacity: Int) extends Module {
  val io = IO(new Bundle {
    val read_address = Input(UInt(Parameters.AddrWidth))
    val write_address = Input(UInt(Parameters.AddrWidth))
    val write_data = Input(UInt(Parameters.DataWidth))
    val write_enable = Input(Bool())
    val write_strobe = Input(Vec(Parameters.WordSize, Bool()))

    val debug_read_address = Input(UInt(Parameters.AddrWidth))

    val read_data = Output(UInt(Parameters.DataWidth))
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  })
  // 按字节分 lane 存储，配合 write_strobe 实现 sb/sh 部分写
  // 存储阵列按 4 个字节 lane 组织（Vec(4, UInt(8.W))），与 write_strobe 一一对应，
  // 这样部分写只需掩掉不写的 lane，其余字节保持原值。
  val mem = SyncReadMem(capacity, Vec(Parameters.WordSize, UInt(Parameters.ByteWidth)))
  // 写通路：把 32 位 write_data 切成 4 个字节 lane（lane i 对应 bits [8i+7:8i]，小端），
  // mem.write 的第三个参数即字节掩码，只有 strobe 为 1 的 lane 被更新。
  // 写地址右移 2：低 2 位字节偏移由掩码表达，不参与字寻址。
  when(io.write_enable) {
    val write_data_vec = Wire(Vec(Parameters.WordSize, UInt(Parameters.ByteWidth)))
    for (i <- 0 until Parameters.WordSize) {
      write_data_vec(i) := io.write_data((i + 1) * Parameters.ByteBits - 1, i * Parameters.ByteBits)
    }
    mem.write((io.write_address >> 2.U).asUInt, write_data_vec, io.write_strobe)
  }
  // 两个读口都是同步读（true.B 表示读使能常开）：本拍给地址、下一拍出数据，
  // 上层流水/扫描逻辑必须按一拍延迟安排时序；读地址同样右移 2 转字地址。
  io.read_data := mem.read((io.read_address >> 2.U).asUInt, true.B).asUInt // SyncReadMem 同步读：地址本拍给出，数据下一拍有效
  io.debug_read_data := mem.read((io.debug_read_address >> 2.U).asUInt, true.B).asUInt
}

// 普通内存提供取指/数据访问路径；按32位字索引时需要将字节地址右移2。
// 主存：CPU 的指令与数据都放在这里（哈佛式双读口、单写口的统一存储）。
// 三个读口可同拍读不同地址：bundle 数据口、取指口、debug 口（调试/查看内存）；
// 写口只有一个，经 bundle 写入，ROMLoader 装载程序时也走这条写通路（仲裁在上层）。
// 同样是同步读，取指与 load 的数据都要下一拍才有效，流水线据此设计。
class Memory(capacity: Int) extends Module {
  val io = IO(new Bundle {
    val bundle = new RAMBundle

    val instruction = Output(UInt(Parameters.DataWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))

    val debug_read_address = Input(UInt(Parameters.AddrWidth))
    val debug_read_data = Output(UInt(Parameters.DataWidth))
  })

  val mem = SyncReadMem(capacity, Vec(Parameters.WordSize, UInt(Parameters.ByteWidth)))
  // 写通路与 BlockRAM 相同：切字节 lane + write_strobe 掩码 + 地址右移 2，
  // 支持 sb/sh/sw 三种粒度；整字写时掩码为 1111。
  when(io.bundle.write_enable) {
    val write_data_vec = Wire(Vec(Parameters.WordSize, UInt(Parameters.ByteWidth)))
    for (i <- 0 until Parameters.WordSize) {
      write_data_vec(i) := io.bundle.write_data((i + 1) * Parameters.ByteBits - 1, i * Parameters.ByteBits)
    }
    mem.write((io.bundle.address >> 2.U).asUInt, write_data_vec, io.bundle.write_strobe)
  }
  // 三个读口：数据口、debug 口、取指口，共用同一存储阵列
  // 三路同步读共用同一阵列：数据口供 load、取指口供 IF 级、debug 口供调试查看，
  // 地址各自右移 2 转字地址；同拍写后读到的是旧值还是新值取决于 BRAM 模式，软件勿依赖。
  io.bundle.read_data := mem.read((io.bundle.address >> 2.U).asUInt, true.B).asUInt
  io.debug_read_data := mem.read((io.debug_read_address >> 2.U).asUInt, true.B).asUInt
  io.instruction := mem.read((io.instruction_address >> 2.U).asUInt, true.B).asUInt
}