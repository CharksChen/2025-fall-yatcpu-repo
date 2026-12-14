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

// 占位主设备：Flipped 表示由它驱动 RAMBundle 的地址/写信号，但永远不发起读写，
// 用于填补总线仲裁的空主设备位。
// 为什么需要它：总线仲裁/多路选择按固定个数的 RAMBundle 主口搭建，
// 某个主口暂未使用时接 Dummy 占位，把信号驱动到确定的空闲值，避免悬空与综合警告。
// 它不产生任何事务：write_enable 恒假、地址恒 0，仲裁器永远不会选中它。
// Flipped 后 read_data 方向朝内，是输入，无需驱动。
class Dummy extends Module {
  val io = IO(new Bundle {
    val bundle = Flipped(new RAMBundle)
  })
  // 四个输出全部接常量空闲值：字节掩码全关、写数据 0、写使能关、地址 0。
  // 即便仲裁逻辑误选到它，也不会对任何从设备产生副作用。
  io.bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B))
  io.bundle.write_data := 0.U
  io.bundle.write_enable := false.B
  io.bundle.address := 0.U
}
