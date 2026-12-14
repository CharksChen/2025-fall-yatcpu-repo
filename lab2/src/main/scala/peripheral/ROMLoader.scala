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
class ROMLoader(capacity: Int) extends Module {
  val io = IO(new Bundle {
    val bundle = Flipped(new RAMBundle)

    val rom_address = Output(UInt(Parameters.AddrWidth))
    val rom_data = Input(UInt(Parameters.InstructionWidth))

    val load_address = Input(UInt(Parameters.AddrWidth))
    val load_finished = Output(Bool())
  })

  val address = RegInit(0.U(32.W)) // 当前搬运的字序号，同时作为 ROM 地址
  val valid = RegInit(false.B)

  io.bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B))
  io.bundle.address := 0.U
  io.bundle.write_data := 0.U
  io.bundle.write_enable := false.B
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
  io.load_finished := valid
  io.rom_address := address
}
