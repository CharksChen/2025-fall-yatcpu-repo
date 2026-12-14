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

package peripheral

import chisel3._
import riscv.Parameters

// ROM 加载器（主设备）：上电后逐字把 InstructionROM 的程序搬到 Memory，
// 写满 capacity 个字后拉高 load_finished，CPU 才开始取指执行。
// 上电装载器（主设备）：复位后自动把 InstructionROM 的程序逐字搬到 Memory 的
// load_address 起始处，搬完拉高 load_finished，顶层据此释放 CPU 开始取指。
// bundle 是 Flipped 的 RAMBundle 主口，经仲裁占用 Memory 写口；rom_address/rom_data 接 ROM。
// capacity 是程序字数（含末尾 NOP），由 InstructionROM 构建期算出后传入。
class ROMLoader(capacity: Int) extends Module {
  val io = IO(new Bundle {
    val bundle = Flipped(new RAMBundle)

    val rom_address = Output(UInt(Parameters.AddrWidth))
    val rom_data = Input(UInt(Parameters.InstructionWidth))

    val load_address = Input(UInt(Parameters.AddrWidth))
    val load_finished = Output(Bool())
  })

  // address 是当前搬运的字序号（同时作 ROM 地址），valid 是完成标志：
  // 搬完最后一字时置 1 并锁存，load_finished 随之拉高且不再落下。
  val address = RegInit(0.U(32.W)) // 当前搬运的字序号，同时作为 ROM 地址
  val valid = RegInit(false.B)

  // 先给 bundle 全部信号赋空闲默认值，下面的 when 再覆写——Chisel 里后赋值的连接优先，
  // 这样搬运结束（when 条件为假）时自动回到不写状态，不会重复写最后一字。
  io.bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B))
  io.bundle.address := 0.U
  io.bundle.write_data := 0.U
  io.bundle.write_enable := false.B
  // 每拍搬一字：ROM 是组合读，rom_data 当拍即为 address 处的指令，直接写入 Memory；
  // 内存字节地址 = load_address + address*4（左移 2），write_strobe 全开做整字写。
  // address 每拍加 1，搬到 capacity-1（最后一字）时同拍置 valid。
  when(address <= (capacity - 1).U) {
    io.bundle.write_enable := true.B
    io.bundle.write_data := io.rom_data
    io.bundle.address := (address << 2.U).asUInt + io.load_address // 字序号左移 2 换算字节地址，再加装载基址
    io.bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(true.B)) // 整字写，4 个字节掩码全开
    address := address + 1.U
    when(address === (capacity - 1).U) {
      valid := true.B // 搬完最后一字后置位并保持，load_finished 随之拉高
    }
  }
  // 搬完后 address 停在 capacity，when 条件为假，写信号回落到默认值，
  // load_finished 保持高电平通知顶层装载完成。
  io.load_finished := valid
  io.rom_address := address
}
