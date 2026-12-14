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

// Basys3 四位数码管动态扫描：digit_mask 低电平有效，轮流只点亮一位，
// 靠视觉暂留看起来四位同时亮。
// 扫描在板载时钟下跑：每位点亮 2^16 个周期，100MHz 时约 0.66ms，
// 四位一帧约 2.6ms（约 380Hz），远高于人眼可察觉的闪烁频率。
class OnboardDigitDisplay extends Module {
  val io = IO(new Bundle {
    val digit_mask = Output(UInt(4.W))
  })

  val counter = RegInit(UInt(16.W), 0.U)
  val digit_mask = RegInit(UInt(4.W), "b0111".U)

  counter := counter + 1.U
  // counter 每溢出一次（2^16 个周期）把点亮位循环左移一位
  // 左移后把移出的最高位加回最低位，让唯一的 0 在四位间循环（0111→1110→…）
  when(counter === 0.U) {
    digit_mask := (digit_mask << 1.U).asUInt + digit_mask(3)
  }
  io.digit_mask := digit_mask
}
