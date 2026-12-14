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

package board.basys3

import chisel3._
import chisel3.util._

// Basys3 七段数码管译码：4 位值（0~9 及 A~F）查表得到段码，低电平点亮。
// 段码位序为 {dp, a, b, c, d, e, f, g}，0 点亮、1 熄灭；
// A~F 额外点亮小数点（最高位为 0），与数字区分。纯组合逻辑，无时钟。
class BCD2Segments extends Module {
  val io = IO(new Bundle {
    val bcd = Input(UInt(4.W))
    val segs = Output(UInt(8.W))
  })

  val bcd = io.bcd
  val segs = Wire(UInt(8.W))

  // 16 种输入已全覆盖，默认值实际取不到，仅作兜底
  // 查表译码；默认值 0xFF 表示全灭
  segs := MuxLookup(
    bcd,
    0xFF.U,
    IndexedSeq(
      0.U -> "b10000001".U,
      1.U -> "b11001111".U,
      2.U -> "b10010010".U,
      3.U -> "b10000110".U,
      4.U -> "b11001100".U,
      5.U -> "b10100100".U,
      6.U -> "b10100000".U,
      7.U -> "b10001111".U,
      8.U -> "b10000000".U,
      9.U -> "b10000100".U,
      10.U -> "b00001000".U,
      11.U -> "b01100000".U,
      12.U -> "b00110001".U,
      13.U -> "b01000010".U,
      14.U -> "b00110000".U,
      15.U -> "b00111000".U,
    )
  )

  io.segs := segs
}

