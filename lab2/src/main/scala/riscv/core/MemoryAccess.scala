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

/*
MemoryAccess：访存级。地址来自 ALU 结果（基址+偏移），数据经 RAMBundle 与存储器/外设交换。
load 按 funct3 从读出的 32 位字中截取 byte/half 并做符号或零扩展；
store 按 funct3 生成每字节的 write_strobe 掩码，并把待写数据移到对应字节通道。
Timer 等 MMIO 外设也挂在同一条 RAMBundle 上，故这里不区分 RAM 与外设。
接口：入 ALU 算好的访存地址、rs2 待写数据、ID 的读写使能、指令 funct3；
出处理好的 load 数据（去 WB），并经 RAMBundle 与外部存储器/外设交换。
邻居：地址来自 EX，数据去 WB 或来自寄存器堆，bundle 经 CPU 顶层
按地址高位片选路由到 RAM 或 Timer 等 MMIO 外设，本模块不区分对象。
纯组合逻辑、无状态：load 当拍读出当拍扩展，store 当拍给出写信号，
真正的存储更新发生在外部 RAM/外设的寄存器、时钟沿生效。
验收问：访问 Timer 为什么也走访存级？
答：MMIO 把外设寄存器映射进地址空间，load/store 就是访问外设的手段，
所以 0x80000004 的 store 经这里发出、被片选路由到 Timer 的 limit。
*/
package riscv.core

import chisel3._
import chisel3.util._
import peripheral.RAMBundle
import riscv.Parameters

// 本模块两块逻辑：load 的截取扩展与 store 的掩码生成，共用地址低位偏移；
// 非访存指令两块都不激活，bundle 输出保持默认值、不产生副作用。
class MemoryAccess extends Module {
  val io = IO(new Bundle() {
    // alu_result 在这里是访存地址（基址+偏移），不是算术结果；
    // reg2_data 是 store 的源数据，load 时不用；funct3 决定宽度与扩展。
    val alu_result = Input(UInt(Parameters.DataWidth))
    val reg2_data = Input(UInt(Parameters.DataWidth))
    val memory_read_enable = Input(Bool())
    val memory_write_enable = Input(Bool())
    val funct3 = Input(UInt(3.W))

    // wb_memory_read_data 是加工后的 load 结果（已截取并扩展到 32 位），
    // 与 bundle.read_data 的原始 32 位字不同，WB 直接选它写回 rd。
    val wb_memory_read_data = Output(UInt(Parameters.DataWidth))

    // Flipped：RAMBundle 以从设备视角定义，CPU 这边方向翻转——
    // address/write_enable/write_data/write_strobe 是输出，read_data 是输入。
    val memory_bundle = Flipped(new RAMBundle)
  })
  // 地址低 2 位是字内字节偏移（0~3）：外部存储器按 32 位字读写，
  // lb/sb 访问哪个字节、lh/sh 访问哪个半字，全靠这两位选通道；
  // 高位地址决定访问哪个字/哪个外设寄存器，不在本模块处理。
  // 字节地址最低2位是32位字内偏移，用于选择byte/half。
  val mem_address_index = io.alu_result(log2Up(Parameters.WordSize) - 1, 0).asUInt

  // 先给全部输出默认值再按 load/store 覆盖：非访存指令 write_enable 为假、
  // 地址照常送出但无人采用，保证不会误写 RAM 或外设寄存器。
  // address 默认就是 ALU 结果，load/store 共用，不必在分支里重复赋值。
  // 为组合输出提供默认值，store分支再覆盖。
  io.memory_bundle.write_enable := false.B
  io.memory_bundle.write_data := 0.U
  io.memory_bundle.address := io.alu_result
  io.memory_bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B))
  io.wb_memory_read_data := 0.U

  // load 加工分两步：先按偏移从 32 位字里截出目标字节/半字，
  // 再扩展到 32 位——lb/lh 符号扩展（Fill 复制最高位，负数保持负），
  // lbu/lhu 零扩展（高位补 0），lw 整字直通。截取靠 Cat 拼接重组，
  // MuxLookup 的默认分支对应偏移 3（表里只列 0/1/2，剩下自然是 3）。
  // 非对齐 lh（偏移 1/3）本实现按高半字处理，教学简化、不抛异常。
  // load 路径：按 funct3 选择 LB/LH/LW/LBU/LHU。LB/LBU 的 MuxLookup 默认分支对应偏移 3；
  // LH/LHU 只分低半字/高半字（偏移 0 与非 0），不处理非对齐访问。Fill(24, 符号位) 即符号扩展。
  when(io.memory_read_enable) {
    val data = io.memory_bundle.read_data
    io.wb_memory_read_data := MuxLookup(
      io.funct3,
      0.U,
      IndexedSeq(
        // lb 四个偏移各取一字节：偏移 0 取 [7:0]、1 取 [15:8]、
        // 2 取 [23:16]、默认（3）取 [31:24]，符号位分别是 bit7/15/23/31。
        InstructionsTypeL.lb -> MuxLookup(
          mem_address_index,
          Cat(Fill(24, data(31)), data(31, 24)),
          IndexedSeq(
            0.U -> Cat(Fill(24, data(7)), data(7, 0)),
            1.U -> Cat(Fill(24, data(15)), data(15, 8)),
            2.U -> Cat(Fill(24, data(23)), data(23, 16))
          )
        ),
        // lbu 与 lb 截取位置相同，区别只在高位补 0 而非复制符号位：
        // 同一字节 0x80，lb 读成 0xFFFFFF80（-128），lbu 读成 0x00000080。
        InstructionsTypeL.lbu -> MuxLookup(
          mem_address_index,
          Cat(Fill(24, 0.U), data(31, 24)),
          IndexedSeq(
            0.U -> Cat(Fill(24, 0.U), data(7, 0)),
            1.U -> Cat(Fill(24, 0.U), data(15, 8)),
            2.U -> Cat(Fill(24, 0.U), data(23, 16))
          )
        ),
        // lh 只分低半字（偏移 0）与高半字（其余偏移），符号扩展 16 位；
        // lhu 同理零扩展。半字访问本应 2 字节对齐，这里不检查对齐。
        InstructionsTypeL.lh -> Mux(
          mem_address_index === 0.U,
          Cat(Fill(16, data(15)), data(15, 0)),
          Cat(Fill(16, data(31)), data(31, 16))
        ),
        InstructionsTypeL.lhu -> Mux(
          mem_address_index === 0.U,
          Cat(Fill(16, 0.U), data(15, 0)),
          Cat(Fill(16, 0.U), data(31, 16))
        ),
        // lw 整字直通：读 MMIO 寄存器（如 Timer 的 limit）用的就是它，
        // 地址偏移为 0 时读到的正是外设寄存器全值。
        InstructionsTypeL.lw -> data
      )
    )
  // store 加工与 load 镜像：write_strobe 是 4 位字节掩码，
  // 哪位为 1 哪个字节通道真正写入；待写数据要左移到与掩码对齐的通道，
  // 否则数据会写进错误的字节。RAM 按掩码逐字节写，Timer 忽略掩码整字写，
  // 所以对 Timer 用 sb 也会整字改 limit，验收按实际行为答。
  // store 路径：write_strobe 每位对应一个字节通道，置 1 的字节才真正写入；
  // SB/SH 还要把数据左移到目标通道与 strobe 对齐。SW 走默认的整字写数据、四字节全开。
  }.elsewhen(io.memory_write_enable) {
    // 先默认整字写数据与写使能，sb/sh 分支再覆盖数据移位与掩码；
    // 掩码先清零再逐位置 1，保证只有目标字节被选中。
    io.memory_bundle.write_data := io.reg2_data
    io.memory_bundle.write_enable := true.B
    io.memory_bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B))
      // sb：掩码只开偏移指向的那一个字节，数据低字节左移偏移乘 8 位
      // 对齐到该通道；移位量用偏移左移 3 位算出（乘 8 的硬件写法）。
    when(io.funct3 === InstructionsTypeS.sb) {
      io.memory_bundle.write_strobe(mem_address_index) := true.B
      io.memory_bundle.write_data := io.reg2_data(Parameters.ByteBits, 0) << (mem_address_index << log2Up(Parameters.ByteBits).U)
      // sh：偏移 0 写低半字（掩码低两位、数据不移），
      // 否则写高半字（掩码高两位、数据左移 16 位），与 lh 的分法对应。
    }.elsewhen(io.funct3 === InstructionsTypeS.sh) {
      when(mem_address_index === 0.U) {
        for (i <- 0 until Parameters.WordSize / 2) {
          io.memory_bundle.write_strobe(i) := true.B
        }
        io.memory_bundle.write_data := io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0)
      }.otherwise {
        for (i <- Parameters.WordSize / 2 until Parameters.WordSize) {
          io.memory_bundle.write_strobe(i) := true.B
        }
        io.memory_bundle.write_data := io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0) << (Parameters
          .WordSize / 2 * Parameters.ByteBits)
      }
      // sw：四字节掩码全开，数据整字直通（上面已默认赋值），
      // 写 MMIO 寄存器正常就用 sw，地址对齐到寄存器偏移即可。
    }.elsewhen(io.funct3 === InstructionsTypeS.sw) {
      for (i <- 0 until Parameters.WordSize) {
        io.memory_bundle.write_strobe(i) := true.B
      }
    }
  }
}
