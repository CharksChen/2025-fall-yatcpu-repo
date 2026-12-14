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


// VGA 时序发生器：640x480 有效区，行/场计数产生 hsync/vsync 与像素坐标。
// Border 为前后沿（porch），Retrace 为同步脉冲宽度，单位均为像素/行。
// 实现方式：行/场计数器扫过可见区+消隐区，坐标即当前扫描位置。
// p_tick 是像素节拍，f_tick 在帧首（0,0）拉高，可作帧同步标志。
// 时序参数为 640x480@60 标准值：行总长 800 像素、帧总高 525 行。
class VGASync extends Module {
  val io = IO(new Bundle {
    val hsync = Output(Bool())
    val vsync = Output(Bool())
    val video_on = Output(Bool())
    val p_tick = Output(Bool())
    val f_tick = Output(Bool())
    val x = Output(UInt(10.W))
    val y = Output(UInt(10.W))
  })

  val DisplayHorizontal = ScreenInfo.DisplayHorizontal
  val DisplayVertical = ScreenInfo.DisplayVertical

  // Border 是消隐区前后肩（porch）：行方向前肩 16、同步 96、后肩 48；
  // 场方向同步 2 行，上下消隐共 43 行。计数器含消隐区一起扫，坐标即当前扫描位置。
  // Max* 是计数上限（总数-1），Retrace*Start/End 是同步脉冲窗口的起止坐标。
  val BorderLeft = 48
  val BorderRight = 16
  val BorderTop = 10
  val BorderBottom = 33

  val RetraceHorizontal = 96
  val RetraceVertical = 2

  val MaxHorizontal = DisplayHorizontal + BorderLeft + BorderRight + RetraceHorizontal - 1 // 一行总长 800 像素（640+48+16+96），计数 0..799
  val MaxVertical = DisplayVertical + BorderTop + BorderBottom + RetraceVertical - 1 // 一帧总高 525 行（480+10+33+2），计数 0..524

  val RetraceHorizontalStart = DisplayHorizontal + BorderRight
  val RetraceHorizontalEnd = RetraceHorizontalStart + RetraceHorizontal - 1

  val RetraceVerticalStart = DisplayVertical + BorderBottom
  val RetraceVerticalEnd = RetraceVerticalStart + RetraceVertical - 1

  // pixel 是 2 位分频计数器，把系统时钟 4 分频成像素节拍；h/v_count 是当前像素坐标，
  // hsync/vsync 先算 next 再寄存输出，避免组合毛刺直接出引脚。
  val pixel = RegInit(UInt(2.W), 0.U)
  val pixel_next = Wire(UInt(2.W))
  val pixel_tick = Wire(Bool())

  val v_count_reg = RegInit(UInt(10.W), 0.U)
  val h_count_reg = RegInit(UInt(10.W), 0.U)

  val v_count_next = Wire(UInt(10.W))
  val h_count_next = Wire(UInt(10.W))

  val vsync_reg = RegInit(Bool(), false.B)
  val hsync_reg = RegInit(Bool(), false.B)

  val vsync_next = Wire(Bool())
  val hsync_next = Wire(Bool())

  pixel_next := pixel + 1.U
  pixel_tick := pixel === 0.U // 2 位计数器 4 分频：每 4 个系统时钟推进一个像素

  // 行计数只在像素节拍推进，到行尾（799）回绕到 0，非节拍周期保持不变；
  // 用使能而非门控时钟实现分频，利于时序收敛。
  h_count_next := Mux(
    pixel_tick,
    Mux(h_count_reg === MaxHorizontal.U, 0.U, h_count_reg + 1.U),
    h_count_reg
  )

  // 场计数只在行尾的像素节拍推进一格，到帧尾（524）回绕，
  // 保证 y 在一整行内稳定，字符行定位不中途跳变。
  v_count_next := Mux(
    pixel_tick && h_count_reg === MaxHorizontal.U,
    Mux(v_count_reg === MaxVertical.U, 0.U, v_count_reg + 1.U),
    v_count_reg
  )

  // 同步脉冲窗口：坐标落入 [可见区+前肩, 再加脉冲宽) 时拉高（本实现高有效），
  // 即 hsync 在 x=656..751、vsync 在 y=513..514 期间有效，经寄存器延迟一拍输出。
  hsync_next := h_count_reg >= RetraceHorizontalStart.U && h_count_reg <= RetraceHorizontalEnd.U
  vsync_next := v_count_reg >= RetraceVerticalStart.U && v_count_reg <= RetraceVerticalEnd.U

  pixel := pixel_next
  hsync_reg := hsync_next
  vsync_reg := vsync_next
  v_count_reg := v_count_next
  h_count_reg := h_count_next

  // video_on 只在可见区（x<640 且 y<480）为真，消隐期 CharacterDisplay 输出黑色；
  // x/y 直接取计数器值透传。
  io.video_on := h_count_reg < DisplayHorizontal.U && v_count_reg < DisplayVertical.U // 仅有效区内为真，消隐期不输出像素
  io.hsync := hsync_reg
  io.vsync := vsync_reg
  io.x := h_count_reg
  io.y := v_count_reg
  io.p_tick := pixel_tick
  io.f_tick := io.x === 0.U && io.y === 0.U
}

// 对外只暴露坐标、video_on 与同步信号，供 CharacterDisplay 取像素
// 对外封装：只暴露坐标、video_on 与同步信号，rgb 由 CharacterDisplay 另行产生。
// 坐标扩到 16 位与 CharacterDisplay/HDMIDisplay 的接口宽度对齐（实际值不超过 799/524）。
class VGADisplay extends Module {
  val io = IO(new Bundle() {
    val x = Output(UInt(16.W))
    val y = Output(UInt(16.W))
    val video_on = Output(Bool())

    val hsync = Output(Bool())
    val vsync = Output(Bool())
  })

  val sync = Module(new VGASync)
  io.hsync := sync.io.hsync
  io.vsync := sync.io.vsync
  io.x := sync.io.x
  io.y := sync.io.y
  // 已知 bug（给定代码，勿改）：video_on 误接 sync.io.y 而非 sync.io.video_on，
  // 实际取 y 的最低位，效果是隔行才允许输出像素；验收时按代码实际行为说明。
  io.video_on := sync.io.y // 已知 bug（给定代码）：应接 sync.io.video_on，此处误接 y，未修复
}
