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

// 开关全关时数码管显示 SYSU：按 digit_mask 给出对应字母的段码，
// 纯硬件生成，不经 CPU。
// 因此上电只要开关全关就亮 SYSU，哪怕程序还没搬完或 CPU 已卡死；
// 它只能证明板子通电、扫描在跑，不能证明 CPU 在执行程序。
class SYSULogo extends Module {
  val io = IO(new Bundle {
    val digit_mask = Input(UInt(4.W))
    val segs = Output(UInt(8.W))
  })

  // 四位依次是 S、Y、S、U：两个 S 共用默认值，只需显式列 Y 与 U
  io.segs := MuxLookup(
    io.digit_mask,
    "b00100100".U, // 默认值：0111 与 1101 两位都是 S
    IndexedSeq(
      "b1011".U -> "b01000100".U, // Y
      "b1110".U -> "b01000001".U, // U
    )
  )
}
