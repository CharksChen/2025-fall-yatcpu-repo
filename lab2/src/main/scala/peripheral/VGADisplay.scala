// Copyright 2021 Howard Lau
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
 * ================= 文件总览：VGA 显示时序发生器 =================
 * 角色：只产生 VGA 的“节拍”，不产生像素颜色。它按 640x480 的
 * 标准时序数像素：水平方向一行共 800 个像素时钟、垂直方向
 * 一帧共 525 行，其中真正显示的区域是 640x480，其余是消隐区
 * （前沿、同步脉冲、后沿），消隐期间不输出有效像素。
 * 组成：VGASync 是时序核心（计数器 + 同步信号生成）；
 * VGADisplay 是薄封装，把 VGASync 的 x/y/hsync/vsync/video_on
 * 引出给顶层。像素颜色由 CharacterDisplay 根据 x/y 算出，
 * 顶层把 x/y/video_on 喂给 CharacterDisplay、把 hsync/vsync
 * 和 rgb 直接接到 VGA 引脚（见 board/basys3/Top.scala）。
 * 与 CPU 总线的连接：本模块不接总线、没有 MMIO 寄存器，纯粹是
 * 自由运行的时序电路；CPU 写显存走 CharacterDisplay 的总线。
 * 输入输出：无输入（只有隐含的 clock/reset）；输出 hsync 行同步、
 * vsync 场同步、video_on 是否在有效显示区、x/y 当前像素坐标
 * （含消隐区，x 范围 0..799、y 范围 0..524），
 * VGASync 另有 p_tick 像素节拍、f_tick 帧起始标志（封装层未引出）。
 * 时钟关系：主时钟被 4 分频当像素时钟用（pixel 计数器 0..3 循环，
 * pixel==0 的那个周期推进一个像素）。若主时钟 100MHz，
 * 像素时钟 25MHz，帧率 25MHz/(800x525) 约 59.5Hz，接近 60Hz。
 * 可能的验收问题：
 * Q1 一行为什么是 800 个像素而不是 640？A：640 显示 + 16 前沿 +
 * 96 行同步 + 48 后沿 = 800，消隐区给显示器回扫留时间。
 * Q2 video_on 是什么？A：x<640 且 y<480 时为真，表示当前坐标
 * 在有效显示区，CharacterDisplay 只在这时输出像素颜色。
 * Q3 x/y 怎么数？A：每 4 个主时钟 x 加 1，x 数满 799 回 0 且
 * y 加 1，y 数满 524 回 0，一帧结束。
 * Q4 hsync/vsync 何时有效？A：x 在 656..751 时 hsync 为高（96 个
 * 像素宽），y 在 513..514 时 vsync 为高（2 行宽），均为高有效。
*/

package peripheral // 本文件属于 peripheral 包

import chisel3._ // Chisel 基础类型：Module、IO、Bundle、RegInit、Mux、Wire 等
// 注意：本文件没 import chisel3.util，所以没有 Cat/Enum 等工具可用，
// 用到的 ScreenInfo 定义在 CharacterDisplay.scala（同包，无需 import）。

// VGASync：VGA 时序核心。写法是经典的“寄存器 + next 组合逻辑”
// 两段式：h_count_reg/v_count_reg 是当前坐标寄存器，
// h_count_next/v_count_next 是组合算出的下一坐标，每周期无条件
// 把 next 打入寄存器；同步信号同样先算 hsync_next/vsync_next
// 再寄存一拍输出（比坐标晚一个主时钟，非一个像素）。
class VGASync extends Module {
  val io = IO(new Bundle {
    val hsync = Output(Bool()) // 行同步输出，Bool，高电平表示正处于行同步脉冲区
    val vsync = Output(Bool()) // 场同步输出，Bool，高电平表示正处于场同步脉冲区
    val video_on = Output(Bool()) // 当前坐标在 640x480 有效显示区内时为真
    val p_tick = Output(Bool()) // 像素节拍：每 4 个主时钟出现一个周期的脉冲
    val f_tick = Output(Bool()) // 帧起始标志：x==0 且 y==0 时为真（持续一个像素时间）
    val x = Output(UInt(10.W)) // 当前水平坐标 0..799，10 位（最大 1023，装得下 799）
    val y = Output(UInt(10.W)) // 当前垂直坐标（行号）0..524，10 位
  })

  // 有效显示区尺寸，取自 CharacterDisplay.scala 的 ScreenInfo：
  // DisplayHorizontal=640，DisplayVertical=480。
  // 下面这些都是 Scala 整数常量，生成硬件时直接代入，不是寄存器。
  val DisplayHorizontal = ScreenInfo.DisplayHorizontal
  val DisplayVertical = ScreenInfo.DisplayVertical

  // 消隐区各段长度（单位：水平是像素、垂直是行），数值来自
  // 640x480@60 标准时序。命名是“边框”视角，实际对应关系：
  // BorderRight=16 是行方向的前沿(front porch，显示区之后、同步之前)，
  // BorderLeft=48 是行方向的后沿(back porch，同步之后、下一行显示之前)。
  val BorderLeft = 48 // 行后沿 48 个像素
  val BorderRight = 16 // 行前沿 16 个像素
  val BorderTop = 10 // 场方向 10 行（标准里这是前沿，见下方 vsync 起点说明）
  val BorderBottom = 33 // 场方向 33 行（标准里这是后沿，见下方 vsync 起点说明）

  val RetraceHorizontal = 96 // 行同步脉冲宽度 96 个像素
  val RetraceVertical = 2 // 场同步脉冲宽度 2 行

  // 一行/一帧的坐标最大值（计数从 0 开始，所以总长减 1）：
  // MaxHorizontal = 640+48+16+96-1 = 799，即一行 800 个像素时钟；
  // MaxVertical = 480+10+33+2-1 = 524，即一帧 525 行。
  val MaxHorizontal = DisplayHorizontal + BorderLeft + BorderRight + RetraceHorizontal - 1
  val MaxVertical = DisplayVertical + BorderTop + BorderBottom + RetraceVertical - 1

  // 行同步脉冲的起止 x 坐标：显示区(0..639) + 前沿(640..655) 之后，
  // RetraceHorizontalStart = 640+16 = 656；
  // RetraceHorizontalEnd = 656+96-1 = 751；之后 752..799 是后沿 48 个。
  val RetraceHorizontalStart = DisplayHorizontal + BorderRight
  val RetraceHorizontalEnd = RetraceHorizontalStart + RetraceHorizontal - 1

  // 场同步脉冲的起止 y 坐标：RetraceVerticalStart = 480+33 = 513，
  // RetraceVerticalEnd = 513+2-1 = 514；之后 515..524 共 10 行。
  // 注意这里用的是 BorderBottom(33) 在同步之前、BorderTop(10) 在
  // 同步之后，与标准时序（前沿 10 行、后沿 33 行，vsync 在
  // 490..491）正好互换，总行数仍是 525，只是同步脉冲位置后移。
  val RetraceVerticalStart = DisplayVertical + BorderBottom
  val RetraceVerticalEnd = RetraceVerticalStart + RetraceVertical - 1

  // 像素分频计数器：2 位，RegInit(类型, 初值) 写法，复位为 0。
  // 它每个主时钟加 1、靠 2 位溢出自然回绕（3+1=0），周期为 4。
  val pixel = RegInit(UInt(2.W), 0.U)
  val pixel_next = Wire(UInt(2.W)) // pixel 的下一值（组合线）
  val pixel_tick = Wire(Bool()) // 像素节拍（组合线）：pixel==0 的那个周期为真

  val v_count_reg = RegInit(UInt(10.W), 0.U) // 行号寄存器，10 位，复位 0（从第一行开始）
  val h_count_reg = RegInit(UInt(10.W), 0.U) // 列坐标寄存器，10 位，复位 0（从第一列开始）

  val v_count_next = Wire(UInt(10.W)) // 下一行号（组合线）
  val h_count_next = Wire(UInt(10.W)) // 下一列坐标（组合线）

  val vsync_reg = RegInit(Bool(), false.B) // 场同步输出寄存器，复位假（不在同步区）
  val hsync_reg = RegInit(Bool(), false.B) // 行同步输出寄存器，复位假

  val vsync_next = Wire(Bool()) // 场同步下一值（组合线）
  val hsync_next = Wire(Bool()) // 行同步下一值（组合线）

  pixel_next := pixel + 1.U // 分频计数器无条件加 1（2 位溢出自动回 0，实现 4 分频）
  pixel_tick := pixel === 0.U // 每 4 个周期有 1 个周期为真，这就是像素时钟的节拍

  // 下一列坐标：只在像素节拍到来时才推进；数到 799 回 0，
  // 否则加 1；非节拍周期保持不变。Mux(条件, 真值, 假值) 是
  // Chisel 的二选一多路选择器，这里嵌套了两层。
  h_count_next := Mux(
    pixel_tick, // 是像素节拍周期吗
    Mux(h_count_reg === MaxHorizontal.U, 0.U, h_count_reg + 1.U), // 节拍到：一行结束回 0，否则加 1
    h_count_reg // 节拍未到：保持当前列
  )

  // 下一行号：只有“像素节拍到 且 正好一行结束(x==799)”时才推进；
  // 数到 524 回 0（一帧结束），否则加 1；其余时间保持。
  v_count_next := Mux(
    pixel_tick && h_count_reg === MaxHorizontal.U, // 一行刚扫完的那个节拍
    Mux(v_count_reg === MaxVertical.U, 0.U, v_count_reg + 1.U), // 一帧结束回 0，否则行号加 1
    v_count_reg // 其余时间保持当前行
  )

  // 同步脉冲的组合判定：坐标落入同步区间就为真（高有效）。
  // 标准 640x480 的 hsync/vsync 是负极性（低有效），这里是高有效，
  // 与标准相反，多数显示器能自动识别极性，但严格说不合规范。
  hsync_next := h_count_reg >= RetraceHorizontalStart.U && h_count_reg <= RetraceHorizontalEnd.U // x 在 656..751
  vsync_next := v_count_reg >= RetraceVerticalStart.U && v_count_reg <= RetraceVerticalEnd.U // y 在 513..514

  // 寄存器更新：每个主时钟把 next 值打入寄存器（无条件赋值，
  // “保持不变”已经编码在 next 的 Mux 里了）。
  pixel := pixel_next // 分频计数器推进
  hsync_reg := hsync_next // 行同步寄存一拍输出（比坐标判定晚一个主时钟）
  vsync_reg := vsync_next // 场同步寄存一拍输出
  v_count_reg := v_count_next // 行号更新
  h_count_reg := h_count_next // 列坐标更新

  // 输出连接：video_on 是组合判定（不寄存），x/y 直接是坐标寄存器，
  // 所以 video_on 与 x/y 严格对齐；hsync/vsync 经过寄存，
  // 比 x/y 晚一个主时钟（四分之一个像素），实际显示无可见影响。
  io.video_on := h_count_reg < DisplayHorizontal.U && v_count_reg < DisplayVertical.U // x<640 且 y<480 才在有效区
  io.hsync := hsync_reg // 行同步输出
  io.vsync := vsync_reg // 场同步输出
  io.x := h_count_reg // 当前列坐标（含消隐区，0..799）
  io.y := v_count_reg // 当前行号（含消隐区，0..524）
  io.p_tick := pixel_tick // 引出像素节拍（封装层 VGADisplay 没有再引出）
  io.f_tick := io.x === 0.U && io.y === 0.U // 坐标回到原点即帧起始；x 在 0 停留 4 个周期，所以它持续 4 个周期而非单周期脉冲
}

// VGADisplay：对外封装，只引出顶层需要的信号。
// 顶层（basys3/Top.scala）把 x/y/video_on 送 CharacterDisplay 算颜色，
// hsync/vsync 直达 VGA 引脚。p_tick/f_tick 在这一层被丢弃不用。
class VGADisplay extends Module {
  val io = IO(new Bundle() {
    val x = Output(UInt(16.W)) // 当前列坐标，16 位（由 10 位零扩展，方便与 CharacterDisplay 的 16 位端口对接）
    val y = Output(UInt(16.W)) // 当前行号，16 位（零扩展）
    val video_on = Output(Bool()) // 是否在有效显示区

    val hsync = Output(Bool()) // 行同步，直达引脚
    val vsync = Output(Bool()) // 场同步，直达引脚
  })

  val sync = Module(new VGASync) // 实例化时序核心
  io.hsync := sync.io.hsync // 行同步透传
  io.vsync := sync.io.vsync // 场同步透传
  io.x := sync.io.x // 列坐标透传（10 位赋给 16 位，Chisel 自动零扩展）
  io.y := sync.io.y // 行号透传（零扩展）
  io.video_on := sync.io.y // 本应是 sync.io.video_on，这里接的是 y 坐标：
  // Bool 赋 UInt 时只取最低位，于是 video_on 实际等于 y 的奇偶位，
  // 逐行交替翻转，而不是“在有效显示区”。按原样保留未改，见回报说明。
}
