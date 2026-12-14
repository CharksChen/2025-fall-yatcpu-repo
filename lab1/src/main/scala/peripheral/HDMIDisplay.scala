// Copyright 2022 hrpccs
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
import chisel3.util._

// HDMI 显示通路（PYNQ 板）：HDMISync 产生 640x480 时序和像素坐标，CharacterDisplay
// 按坐标给出 rgb，这里经 TMDS 8b/10b 编码、10:1 串行化、差分输出送 HDMI 接口。
// PLL/串行/差分部分是板级原语的封装（文件后半部分）。
// 时序发生器：行/场计数器扫过可见区+消隐区；hsync/vsync 不出引脚，
// 而是经蓝通道的控制码送出（见 TMDS 编码与顶层连接）。
// x_next/y_next 是下一像素坐标，供同步读的字符缓冲/FontROM 提前一拍取数对齐。
// p_tick 是像素节拍，f_tick 在帧首（0,0）拉高一拍，可作帧同步标志。
class HDMISync extends Module {
  val io = IO(new Bundle {
    val hsync = Output(Bool())
    val vsync = Output(Bool())
    val video_on = Output(Bool())
    val p_tick = Output(Bool())
    val f_tick = Output(Bool())
    val x = Output(UInt(10.W))
    val y = Output(UInt(10.W))
    val x_next = Output(UInt(10.W))
    val y_next = Output(UInt(10.W))
  })

  val DisplayHorizontal = ScreenInfo.DisplayHorizontal
  val DisplayVertical = ScreenInfo.DisplayVertical

  // 640x480 时序：Border 为前后肩（porch），Retrace 为同步脉冲宽度，
  // 行总长 800 像素、帧总高 525 行（与 VGADisplay 相同）
  // 时序参数（640x480@60 标准值）：Border 为消隐区前后肩，Retrace 为同步脉冲宽；
  // 行总长 640+16+96+48=800 像素，帧总高 480+33+2+10=525 行，计数含消隐区一起扫。
  val BorderLeft = 48
  val BorderRight = 16
  val BorderTop = 10
  val BorderBottom = 33

  val RetraceHorizontal = 96
  val RetraceVertical = 2

  val MaxHorizontal = DisplayHorizontal + BorderLeft + BorderRight + RetraceHorizontal - 1
  val MaxVertical = DisplayVertical + BorderTop + BorderBottom + RetraceVertical - 1

  val RetraceHorizontalStart = DisplayHorizontal + BorderRight
  val RetraceHorizontalEnd = RetraceHorizontalStart + RetraceHorizontal - 1

  val RetraceVerticalStart = DisplayVertical + BorderBottom
  val RetraceVerticalEnd = RetraceVerticalStart + RetraceVertical - 1

  // pixel 是分频计数器：系统时钟被 5 分频成像素节拍；h/v_count 是当前像素的行列坐标，
  // hsync/vsync 先算 next 再寄存输出，避免组合毛刺直接出引脚。
  val pixel = RegInit(UInt(3.W), 0.U)
  val pixel_next = Wire(UInt(3.W))
  val pixel_tick = Wire(Bool())

  val v_count_reg = RegInit(UInt(10.W), 0.U)
  val h_count_reg = RegInit(UInt(10.W), 0.U)

  val v_count_next = Wire(UInt(10.W))
  val h_count_next = Wire(UInt(10.W))

  val vsync_reg = RegInit(Bool(), false.B)
  val hsync_reg = RegInit(Bool(), false.B)

  val vsync_next = Wire(Bool())
  val hsync_next = Wire(Bool())

  pixel_next := Mux(pixel === 4.U, 0.U, pixel + 1.U) // 每 5 个主时钟出一个像素节拍（p_tick）
  pixel_tick := pixel === 0.U

  // 行计数只在像素节拍推进，到行尾（MaxHorizontal=799）回绕到 0；
  // 非节拍周期保持不变，等效于用使能信号而非门控时钟，利于时序收敛。
  h_count_next := Mux(
    pixel_tick,
    Mux(h_count_reg === MaxHorizontal.U, 0.U, h_count_reg + 1.U),
    h_count_reg
  )

  // 场计数只在行尾的像素节拍推进一格，到帧尾（MaxVertical=524）回绕，
  // 这样 y 在一整行内保持稳定，字符行定位不会中途跳变。
  v_count_next := Mux(
    pixel_tick && h_count_reg === MaxHorizontal.U,
    Mux(v_count_reg === MaxVertical.U, 0.U, v_count_reg + 1.U),
    v_count_reg
  )

  // 同步脉冲窗口：坐标落入 [可见区+前肩, 再加脉冲宽) 区间时拉高，
  // 即 hsync 在 x=656..751、vsync 在 y=513..514 期间有效（本实现为高有效）。
  hsync_next := h_count_reg >= RetraceHorizontalStart.U && h_count_reg <= RetraceHorizontalEnd.U
  vsync_next := v_count_reg >= RetraceVerticalStart.U && v_count_reg <= RetraceVerticalEnd.U

  pixel := pixel_next
  hsync_reg := hsync_next
  vsync_reg := vsync_next
  v_count_reg := v_count_next
  h_count_reg := h_count_next

  // video_on 只在可见区（x<640 且 y<480）为真，消隐期编码器改发控制码；
  // x/y 直接取计数器值，x_next/y_next 取 next 值供提前取像素。
  io.video_on := h_count_reg < DisplayHorizontal.U && v_count_reg < DisplayVertical.U
  io.hsync := hsync_reg
  io.vsync := vsync_reg
  io.x := h_count_reg
  io.y := v_count_reg
  io.x_next := h_count_next
  io.y_next := v_count_next
  io.p_tick := pixel_tick
  io.f_tick := io.x === 0.U && io.y === 0.U
}

// TMDS 编码器（每种颜色一路）：8 位颜色先经 XOR/XNOR 链式编码减少跳变
// （q_m(8) 标记用了哪种），再按直流平衡 disparity 决定是否取反，扩成 10 位；
// 消隐期不发颜色，改发控制码。
// TMDS 8b/10b 编码分两步：先用 XOR/XNOR 链把 8 位颜色扩成 9 位 q_m（减少跳变、
// 降低 EMI，q_m(8) 记录用了哪条链），再按累计直流偏差 disparity 决定是否取反，
// 补上第 10 位后输出，保证长期 0/1 个数平衡、无直流分量。
// 每种颜色各实例化一路；消隐期不发颜色，改发固定控制码字。
class TMDS_encoder extends Module {
  val io = IO(new Bundle() {
    val video_data = Input(UInt(8.W)) //r,g,b,8bit
    val control_data = Input(UInt(2.W))
    val video_on = Input(Bool())
    val TMDS = Output(UInt(10.W))
  })
  // 第一步选链：数输入中 1 的个数，1 多时用 XNOR 链、1 少时用 XOR 链，
  // 目的都是让 q_m 中跳变次数最少；q_m 寄存一拍，与 disparity 更新同拍对齐。
  val Nb1s = PopCount(io.video_data)
  val xored = xorfct(io.video_data)
  val xnored = xnorfct(io.video_data)
  val XNOR = (Nb1s > 4.U(4.W)) || (Nb1s === 4.U(4.W) && io.video_data(0) === 0.U)
  val q_m = RegInit(0.U(9.W))
  val diffSize = 4
  val diff = RegInit(0.S(diffSize.W))
  q_m := Mux(
    XNOR,
    xnored,
    xored
  )
  val disparitySize = 4
  val disparityReg = RegInit(0.S(disparitySize.W)) // 累计直流偏差（已发码中 1 与 0 的个数差）
  diff := PopCount(q_m).asSInt - 4.S
  val doutReg = RegInit("b1010101011".U(10.W))

  // XOR 链：res(i)=res(i-1)^vin(i)，逐位链式异或，res(8)=1 标记用了 XOR 链；
  // XNOR 链同理取反、res(8)=0。解码端靠这一位逆运算还原 8 位颜色。
  // 511.U 只是把 Vec 初始化成 9 位宽的占位值，随后逐位覆写。
  def xorfct(value: UInt): UInt = {
    val vin = VecInit(value.asBools)
    val res = VecInit(511.U.asBools)
    res(0) := vin(0)
    for (i <- 1 to 7) {
      res(i) := res(i - 1) ^ vin(i)
    }
    res(8) := 1.U
    res.asUInt
  }

  def xnorfct(value: UInt): UInt = {
    val vin = VecInit(value.asBools)
    val res = VecInit(511.U.asBools)
    res(0) := vin(0)
    for (i <- 1 to 7) {
      res(i) := !(res(i - 1) ^ vin(i))
    }
    res(8) := 0.U
    res.asUInt
  }

  // 消隐期：发固定控制码，蓝通道的 control_data 载着 vsync/hsync
  // 消隐期控制码：control_data 两位共 4 种组合对应 4 个固定码字（此处显式写出 3 种，
  // 余下一种即默认值 b1010101011），同时清零 disparity，下一行可见区重新累计。
  when(io.video_on === false.B) {
    disparityReg := 0.S
    doutReg := "b1010101011".U(10.W)
    switch(io.control_data) {
      is("b00".U(2.W)) {
        doutReg := "b1101010100".U(10.W)
      }
      is("b01".U(2.W)) {
        doutReg := "b0010101011".U(10.W)
      }
      is("b10".U(2.W)) {
        doutReg := "b0101010100".U(10.W)
      }
    }
  }.otherwise {
    // 第二步直流平衡：diff 是 q_m 中 1 的个数与 4 的差（正表示 1 偏多）。
    // 偏差为零时按 q_m(8) 决定取反与否；偏差与 diff 同号（继续恶化）时强制取反纠偏；
    // 异号时原样发送让偏差自然回落。码字高 2 位标记是否取反及所用链，供解码端还原。
    when(disparityReg === 0.S || diff === 0.S) {
      when(q_m(8) === false.B) {
        doutReg := "b10".U(2.W) ## ~q_m(7, 0)
        disparityReg := disparityReg - diff
      }.otherwise {
        doutReg := "b01".U(2.W) ## q_m(7, 0)
        disparityReg := disparityReg + diff
      }
    }.elsewhen((!diff(diffSize - 1) && !disparityReg(disparitySize - 1))
      || (diff(diffSize - 1) && disparityReg(disparitySize - 1))) {
      doutReg := 1.U(1.W) ## q_m(8) ## ~q_m(7, 0)
      when(q_m(8)) {
        disparityReg := disparityReg + 1.S - diff
      }.otherwise {
        disparityReg := disparityReg - diff
      }
    }.otherwise {
      doutReg := 0.U(1.W) ## q_m
      when(q_m(8)) {
        disparityReg := disparityReg + diff
      }.otherwise {
        disparityReg := disparityReg - 1.S + diff
      }
    }
  }

  io.TMDS := doutReg
}

// HDMI 顶层：把 CharacterDisplay 的 rgb 与时序信号变成 TMDS 差分对出引脚。
// 通路：HDMISync 给坐标/同步 -> 三路 TMDS 编码（R/G/B）-> 10:1 串行化 -> 差分缓冲。
// x/y/video_on 原样透传给 CharacterDisplay，rgb 由它按坐标回送。
// PLL、串行器、差分缓冲是板级原语封装（文件后半部分），仿真时通常不实例化本模块。
class HDMIDisplay extends Module {
  val io = IO(new Bundle() {
    val rgb = Input(UInt(24.W))
    val x = Output(UInt(16.W))
    val y = Output(UInt(16.W))
    val x_next = Output(UInt(16.W))
    val y_next = Output(UInt(16.W))
    val video_on = Output(Bool())

    val TMDSclk_p = Output(Bool())
    val TMDSdata_p = Output(UInt(3.W))
    val TMDSclk_n = Output(Bool())
    val TMDSdata_n = Output(UInt(3.W))
  })
  val rgb = io.rgb
  val pixel_clk = Wire(Bool())
  val hsync = Wire(Bool())
  val vsync = Wire(Bool())
  val sync = Module(new HDMISync)

  io.x := sync.io.x
  io.y := sync.io.y
  io.x_next := sync.io.x_next
  io.y_next := sync.io.y_next
  io.video_on := sync.io.video_on

  hsync := sync.io.hsync
  vsync := sync.io.vsync
  pixel_clk := sync.io.p_tick

  // TMDS_PLLVR is a vivado IP core, check it in /verilog/pynq/TMDS_PLLVR.v
  val serial_clk = Wire(Clock())
  val pll_lock = Wire(Bool())
  val tmdspll = Module(new TMDS_PLLVR)
  val rst = Wire(Reset())
  tmdspll.io.clkin := pixel_clk.asClock
  serial_clk := tmdspll.io.clkout
  pll_lock := tmdspll.io.lock
  tmdspll.io.reset := reset
  rst := ~pll_lock // PLL 未锁定前，编码/串行部分保持复位

  val tmds = Wire(UInt(3.W))
  val tmds_clk = Wire(Bool())
  // 编码与串行部分工作在像素时钟域（p_tick 当时钟用），PLL 未锁定前由 rst 保持复位，
  // 避免串行时钟不稳定时发出乱码；串行器内部再用 PLL 的高速时钟逐位移出。
  withClockAndReset(pixel_clk.asClock, rst) {
    val tmds_channel1 = Wire(UInt(10.W))
    val tmds_channel2 = Wire(UInt(10.W))
    val tmds_channel0 = Wire(UInt(10.W))

    val tmds_green = Module(new TMDS_encoder)
    val tmds_red = Module(new TMDS_encoder)
    val tmds_blue = Module(new TMDS_encoder)

    tmds_red.io.video_on := sync.io.video_on
    tmds_blue.io.video_on := sync.io.video_on
    tmds_green.io.video_on := sync.io.video_on

    tmds_blue.io.control_data := sync.io.vsync ## sync.io.hsync // 同步信号只走蓝通道
    tmds_green.io.control_data := 0.U
    tmds_red.io.control_data := 0.U

    tmds_red.io.video_data := rgb(23, 16) // rgb 按 R/G/B 三字节拆给三路编码器
    tmds_blue.io.video_data := rgb(7, 0)
    tmds_green.io.video_data := rgb(15, 8)

    tmds_channel0 := tmds_blue.io.TMDS
    tmds_channel1 := tmds_green.io.TMDS
    tmds_channel2 := tmds_red.io.TMDS

    // 三路 10 位码字各经一个 10:1 串行器：像素时钟装载一字，高速串行时钟逐 bit 发出，
    // 通道顺序 0=蓝、1=绿、2=红，与 HDMI 引脚定义一致。
    val serdesBlue = Module(new Oser10Module())
    serdesBlue.io.data := tmds_channel0
    serdesBlue.io.fclk := serial_clk

    val serdesGreen = Module(new Oser10Module())
    serdesGreen.io.data := tmds_channel1
    serdesGreen.io.fclk := serial_clk

    val serdesRed = Module(new Oser10Module())
    serdesRed.io.data := tmds_channel2
    serdesRed.io.fclk := serial_clk

    tmds := serdesRed.io.q ## serdesGreen.io.q ## serdesBlue.io.q

    // 时钟通道串行发 1111100000，形成 50% 占空比的像素时钟波形（p_tick 占空比只有 20%）
    val serdesClk = Module(new Oser10Module())
    serdesClk.io.data := "b1111100000".U(10.W)
    serdesClk.io.fclk := serial_clk

    tmds_clk := serdesClk.io.q

    // 每路串行信号经差分缓冲变成 p/n 一对输出（TMDS 是差分信号，抗干扰、摆幅小），
    // 时钟通道同样差分输出，供接收端恢复像素时钟。
    val buffDiffBlue = Module(new OBUFDS)
    buffDiffBlue.io.I := tmds(0)
    val buffDiffGreen = Module(new OBUFDS)
    buffDiffGreen.io.I := tmds(1)
    val buffDiffRed = Module(new OBUFDS)
    buffDiffRed.io.I := tmds(2)
    val buffDiffClk = Module(new OBUFDS)
    buffDiffClk.io.I := tmds_clk

    io.TMDSclk_p := buffDiffClk.io.O
    io.TMDSclk_n := buffDiffClk.io.OB
    io.TMDSdata_p := buffDiffRed.io.O ## buffDiffGreen.io.O ## buffDiffBlue.io.O
    io.TMDSdata_n := buffDiffRed.io.OB ## buffDiffGreen.io.OB ## buffDiffBlue.io.OB
  }
}

//----------------------------------------
//PLL frequency multiplier using BlackBox
// PLL 黑盒：Vivado IP 核，由像素时钟倍频出串行高速时钟，lock 表示已锁定；
// 本体在 verilog/pynq/TMDS_PLLVR.v，Chisel 侧只声明端口。
class TMDS_PLLVR extends BlackBox {
  val io = IO(new Bundle {
    val clkin = Input(Clock())
    val reset = Input(Reset())
    val clkout = Output(Clock())
    val clkoutd = Output(Clock())
    val lock = Output(Bool())
  })
}

/* OSER10 : serializer 10:1*/
// 10:1 串行器的行为模型：在高速时钟 FCLK 域用 0..9 计数器轮流选 D0..D9 输出，
// 即低位先发，与 TMDS 码字发送顺序一致；PCLK 为像素时钟（本模型未实际使用）。
class OSER10 extends Module {
  val io = IO(new Bundle {
    val Q = Output(Bool()) // OSER10 data output signal
    val D0 = Input(Bool())
    val D1 = Input(Bool())
    val D2 = Input(Bool())
    val D3 = Input(Bool())
    val D4 = Input(Bool())
    val D5 = Input(Bool())
    val D6 = Input(Bool())
    val D7 = Input(Bool())
    val D8 = Input(Bool())
    val D9 = Input(Bool()) //  OSER10 data input signal
    val PCLK = Input(Clock()) // Primary clock input signal
    val FCLK = Input(Clock()) // High speed clock input signal
    val RESET = Input(Reset()) // Asynchronous reset input signal,
    //active-high.
  })
  withClockAndReset(io.FCLK, io.RESET) {
    val count = RegInit(0.U(4.W))
    val countnext = Wire(UInt(4.W))
    io.Q := MuxLookup(
      count,
      0.U,
      IndexedSeq(
        0.U -> io.D0.asBool,
        1.U -> io.D1.asBool,
        2.U -> io.D2.asBool,
        3.U -> io.D3.asBool,
        4.U -> io.D4.asBool,
        5.U -> io.D5.asBool,
        6.U -> io.D6.asBool,
        7.U -> io.D7.asBool,
        8.U -> io.D8.asBool,
        9.U -> io.D9.asBool
      )
    )
    countnext := Mux(
      count === 9.U, 0.U, count + 1.U
    )
    count := countnext
  }
}

// 适配层：把 10 位码字拆到 OSER10 的 D0..D9（data(0) 先发），
// 时钟/复位直连上级，隐藏原语的端口细节。
class Oser10Module extends Module {
  val io = IO(new Bundle {
    val q = Output(Bool())
    val data = Input(UInt(10.W))
    val fclk = Input(Clock()) // Fast clock
  })

  val osr10 = Module(new OSER10())
  io.q := osr10.io.Q
  osr10.io.D0 := io.data(0)
  osr10.io.D1 := io.data(1)
  osr10.io.D2 := io.data(2)
  osr10.io.D3 := io.data(3)
  osr10.io.D4 := io.data(4)
  osr10.io.D5 := io.data(5)
  osr10.io.D6 := io.data(6)
  osr10.io.D7 := io.data(7)
  osr10.io.D8 := io.data(8)
  osr10.io.D9 := io.data(9)
  osr10.io.PCLK := clock
  osr10.io.FCLK := io.fclk
  osr10.io.RESET := reset
}

/* 差分输出缓冲（板级原语） */
// 差分输出缓冲黑盒：单端输入 I 变为差分对 O/OB，是 FPGA 板级原语，
// Chisel 侧只声明端口，综合时映射到器件的差分输出缓冲。
class OBUFDS extends BlackBox {
  val io = IO(new Bundle {
    val O = Output(Bool())
    val OB = Output(Bool())
    val I = Input(Bool())
  })
}
//-----------------------------------------


//-----------------------------------------


