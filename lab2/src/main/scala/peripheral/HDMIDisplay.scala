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

/*
 * ================= 文件总览：HDMI 显示输出 =================
 * 角色：把 CharacterDisplay 算出的 24 位 RGB 像素，按 HDMI/DVI
 *       的 TMDS 串行协议送出芯片。HDMI 视频部分与 DVI 相同：
 *       三条数据通道（蓝/绿/红）加一条时钟通道，每条都是差分对
 *       （p/n 两根线），每像素每通道把 8 位颜色编码成 10 位
 *       TMDS 码字，再以 10 倍像素时钟的速率逐位串行发出。
 * 组成（自下而上）：
 *       HDMISync    时序发生器，与 VGADisplay 的 VGASync 几乎相同
 *                   （640x480、一行 800、一帧 525），区别是主时钟
 *                   5 分频得像素节拍，并多引出 x_next/y_next
 *                   下一坐标（供提前取像素补偿存储器延迟）；
 *       TMDS_encoder 8 位转 10 位编码器，每通道一个，共三个；
 *       HDMIDisplay 顶层组装：同步 + 三个编码器 + 串行化 + 差分输出；
 *       TMDS_PLLVR  Vivado PLL IP 的 BlackBox 声明（Verilog 实现
 *                   在 verilog/pynq/TMDS_PLLVR.v），把 25MHz 像素
 *                   时钟倍频出 250MHz 串行时钟；
 *       OSER10/Oser10Module 10:1 并串转换（逐位轮流输出）；
 *       OBUFDS      Xilinx 差分输出缓冲的 BlackBox 声明。
 * 与 CPU 总线的连接：本模块不接总线、没有 MMIO 寄存器。
 *       顶层（board/pynq/Top.scala）把本模块的 x/y/video_on 喂给
 *       CharacterDisplay、把 CharacterDisplay 的 rgb 接回本模块，
 *       TMDS 差分信号直达 HDMI 引脚；CPU 写显存走 CharacterDisplay
 *       的总线（deviceSelect=1，0x2000_0000 段）。
 * 时钟关系：主时钟 5 分频得像素节拍 p_tick（PYNQ 主时钟 125MHz
 *       时像素时钟 25MHz，帧率 25MHz/(800x525) 约 59.5Hz）；
 *       编码器跑在 p_tick 当时钟的时钟域里；PLL 把 25MHz 倍频
 *       40 倍再 4 分频得 250MHz 串行时钟（另有一路 100MHz
 *       clkoutd 未使用），正好每像素周期串出 10 位。
 * 通道分配（HDMI 标准）：通道 0 = 蓝色 + 行/场同步控制信号，
 *       通道 1 = 绿色，通道 2 = 红色；消隐期间不发像素，
 *       改发固定的控制码字（control token）承载同步信号。
 * 可能的验收问题：
 *   Q1 为什么 8 位颜色要编成 10 位？A：TMDS 编码减少跳变、
 *      保持直流平衡（1 和 0 个数接近），适合高速差分传输，
 *      显示器端按同一规则解码还原 8 位。
 *   Q2 同步信号走哪条通道？A：消隐期蓝色通道的控制码字里，
 *      control_data = vsync 拼接 hsync；红/绿通道控制位恒 0。
 *   Q3 串行速率为什么是像素时钟 10 倍？A：每像素每通道要发
 *      一个 10 位码字，25MHz 像素时钟对应 250Mbit/s 每通道。
 *   Q4 x_next/y_next 干什么用？A：提前一像素给出下一坐标，
 *      供显存/字库同步读延迟补偿；当前顶层未使用，接的是 x/y。
 */

package peripheral // 本文件属于 peripheral 包

import chisel3._ // Chisel 基础类型：Module、IO、Bundle、RegInit、Mux、BlackBox 等
import chisel3.util._ // 工具库：PopCount（数 1 的个数）、MuxLookup、switch/is、Cat 的 ## 写法等

// HDMISync：HDMI 时序发生器。结构与 VGASync 相同（坐标计数器 +
// next 组合逻辑 + 同步信号寄存一拍），时序参数也完全相同
// （640x480 有效区、一行 800、一帧 525），仅两处不同：
// 分频比是 5 而非 4，且多输出 x_next/y_next 下一坐标。
class HDMISync extends Module {
  val io = IO(new Bundle {
    val hsync = Output(Bool()) // 行同步，高电平表示处于行同步脉冲区
    val vsync = Output(Bool()) // 场同步，高电平表示处于场同步脉冲区
    val video_on = Output(Bool()) // 当前坐标在 640x480 有效显示区内时为真
    val p_tick = Output(Bool()) // 像素节拍：每 5 个主时钟出现一个周期的脉冲
    val f_tick = Output(Bool()) // 帧起始标志：x==0 且 y==0 时为真（持续一个像素时间）
    val x = Output(UInt(10.W)) // 当前列坐标 0..799，10 位
    val y = Output(UInt(10.W)) // 当前行号 0..524，10 位
    val x_next = Output(UInt(10.W)) // 下一列坐标（组合输出，比 x 提前一个像素节拍）
    val y_next = Output(UInt(10.W)) // 下一行号（组合输出）
  })

  // 有效显示区尺寸，取自 CharacterDisplay.scala 的 ScreenInfo（640x480）。
  val DisplayHorizontal = ScreenInfo.DisplayHorizontal
  val DisplayVertical = ScreenInfo.DisplayVertical

  // 消隐区各段长度，数值来自 640x480@60 标准时序：
  // BorderRight=16 是行前沿、BorderLeft=48 是行后沿。
  val BorderLeft = 48 // 行后沿 48 个像素
  val BorderRight = 16 // 行前沿 16 个像素
  val BorderTop = 10 // 场方向 10 行（标准里是前沿，见下方 vsync 起点说明）
  val BorderBottom = 33 // 场方向 33 行（标准里是后沿，见下方 vsync 起点说明）

  val RetraceHorizontal = 96 // 行同步脉冲宽度 96 个像素
  val RetraceVertical = 2 // 场同步脉冲宽度 2 行

  // 坐标最大值（从 0 数起，总长减 1）：
  // MaxHorizontal = 640+48+16+96-1 = 799，一行 800 个像素时钟；
  // MaxVertical   = 480+10+33+2-1  = 524，一帧 525 行。
  val MaxHorizontal = DisplayHorizontal + BorderLeft + BorderRight + RetraceHorizontal - 1
  val MaxVertical = DisplayVertical + BorderTop + BorderBottom + RetraceVertical - 1

  // 行同步起止 x：656（=640+16）到 751（=656+96-1），之后 752..799 为后沿。
  val RetraceHorizontalStart = DisplayHorizontal + BorderRight
  val RetraceHorizontalEnd = RetraceHorizontalStart + RetraceHorizontal - 1

  // 场同步起止 y：513（=480+33）到 514（=513+2-1），之后 515..524 共 10 行。
  // 与 VGASync 相同：同步前是 33 行、同步后是 10 行，
  // 与标准时序（前沿 10、后沿 33，vsync 在 490..491）互换，
  // 总行数仍 525，只是同步脉冲位置后移。
  val RetraceVerticalStart = DisplayVertical + BorderBottom
  val RetraceVerticalEnd = RetraceVerticalStart + RetraceVertical - 1

  // 像素分频计数器：3 位（要数 0..4 共 5 个状态，2 位不够），复位 0。
  val pixel = RegInit(UInt(3.W), 0.U)
  val pixel_next = Wire(UInt(3.W)) // 分频计数下一值（组合线）
  val pixel_tick = Wire(Bool()) // 像素节拍（组合线）：pixel==0 的周期为真

  val v_count_reg = RegInit(UInt(10.W), 0.U) // 行号寄存器，10 位，复位 0
  val h_count_reg = RegInit(UInt(10.W), 0.U) // 列坐标寄存器，10 位，复位 0

  val v_count_next = Wire(UInt(10.W)) // 下一行号（组合线）
  val h_count_next = Wire(UInt(10.W)) // 下一列坐标（组合线）

  val vsync_reg = RegInit(Bool(), false.B) // 场同步输出寄存器，复位假
  val hsync_reg = RegInit(Bool(), false.B) // 行同步输出寄存器，复位假

  val vsync_next = Wire(Bool()) // 场同步下一值（组合线）
  val hsync_next = Wire(Bool()) // 行同步下一值（组合线）

  // 分频计数 0..4 循环：数到 4 回 0，否则加 1，实现 5 分频。
  // （VGASync 是 2 位计数器靠溢出回绕实现 4 分频，这里 5 不是
  //  2 的幂，必须显式判断回绕。）
  pixel_next := Mux(pixel === 4.U, 0.U, pixel + 1.U)
  pixel_tick := pixel === 0.U // 每 5 个主时钟有 1 个周期为真，即像素时钟节拍

  // 下一列坐标：像素节拍到才推进，数到 799 回 0，否则加 1；
  // 非节拍周期保持。Mux 嵌套两层。
  h_count_next := Mux(
    pixel_tick, // 是像素节拍周期吗
    Mux(h_count_reg === MaxHorizontal.U, 0.U, h_count_reg + 1.U), // 节拍到：一行结束回 0，否则加 1
    h_count_reg // 节拍未到：保持当前列
  )

  // 下一行号：像素节拍到且一行结束(x==799)才推进，
  // 数到 524 回 0（一帧结束），否则加 1；其余时间保持。
  v_count_next := Mux(
    pixel_tick && h_count_reg === MaxHorizontal.U, // 一行刚扫完的那个节拍
    Mux(v_count_reg === MaxVertical.U, 0.U, v_count_reg + 1.U), // 一帧结束回 0，否则行号加 1
    v_count_reg // 其余时间保持当前行
  )

  // 同步脉冲组合判定：坐标落入同步区间为真（高有效；
  // 标准 640x480 为负极性，这里相反，与 VGASync 一致）。
  hsync_next := h_count_reg >= RetraceHorizontalStart.U && h_count_reg <= RetraceHorizontalEnd.U // x 在 656..751
  vsync_next := v_count_reg >= RetraceVerticalStart.U && v_count_reg <= RetraceVerticalEnd.U // y 在 513..514

  // 寄存器更新：每主时钟把 next 打入寄存器（保持不变已编码在 Mux 里）。
  pixel := pixel_next // 分频计数推进
  hsync_reg := hsync_next // 行同步寄存一拍（比坐标晚一个主时钟）
  vsync_reg := vsync_next // 场同步寄存一拍
  v_count_reg := v_count_next // 行号更新
  h_count_reg := h_count_next // 列坐标更新

  // 输出：video_on/x/y 组合或直出，与坐标严格对齐；
  // hsync/vsync 经寄存晚一个主时钟（五分之一像素）；
  // x_next/y_next 直接引出组合的 next 值，供外部提前取像素。
  io.video_on := h_count_reg < DisplayHorizontal.U && v_count_reg < DisplayVertical.U // x<640 且 y<480
  io.hsync := hsync_reg // 行同步输出
  io.vsync := vsync_reg // 场同步输出
  io.x := h_count_reg // 当前列坐标 0..799
  io.y := v_count_reg // 当前行号 0..524
  io.x_next := h_count_next // 下一列坐标（非节拍周期等于当前列，节拍周期等于将要变成的列）
  io.y_next := v_count_next // 下一行号
  io.p_tick := pixel_tick // 像素节拍（顶层拿它当时钟喂编码器和 PLL）
  io.f_tick := io.x === 0.U && io.y === 0.U // 帧起始；x 在 0 停留 5 个周期，故持续 5 个周期
}

// TMDS_encoder：TMDS 8 位转 10 位编码器（DVI/HDMI 规范算法）。
// 两个阶段：
//  阶段一（转移最小化）：把 8 位数据逐位异或（或同或）链式编码
//    成 9 位 q_m，减少电平跳变次数；选异或还是同或取决于
//    数据中 1 的个数，q_m[8] 记录用了哪种（1=异或、0=同或）。
//  阶段二（直流平衡）：根据历史偏差 disparity 决定是否把
//    q_m[7:0] 取反后发出，使长期看 1 和 0 的总数接近相等；
//    q_out[9] 记录是否取反（1=取反），q_out[8] 抄 q_m[8]。
//  消隐期（video_on 为假）不编码像素，改发 4 种固定控制码字
//  之一，由 control_data 两位决定，同步信号就藏在这里。
// 本实现是流水线化的：q_m、diff、doutReg 都是寄存器，
// 输入像素要经过数个像素时钟才出现在 TMDS 输出上（三通道
// 延迟一致，画面只是整体晚几个像素，不影响显示）。
class TMDS_encoder extends Module {
  val io = IO(new Bundle() {
    val video_data = Input(UInt(8.W)) //r,g,b,8bit（一个颜色分量，8 位）
    val control_data = Input(UInt(2.W)) // 消隐期控制位 2 位（蓝通道接 vsync/hsync，红绿接 0）
    val video_on = Input(Bool()) // 有效区为真发像素码字，消隐区为假发控制码字
    val TMDS = Output(UInt(10.W)) // 编码后的 10 位码字，送串行化模块
  })
  val Nb1s = PopCount(io.video_data) // 数 video_data 中 1 的个数（0..8，组合逻辑）
  val xored = xorfct(io.video_data) // 异或链编码结果 9 位（组合，函数定义在下方）
  val xnored = xnorfct(io.video_data) // 同或链编码结果 9 位（组合）
  // 选同或的条件（规范规定）：1 的个数多于 4，或恰好 4 且最低位为 0。
  // 直觉：1 多时用同或链能让 q_m 里 1 变少、跳变也少。
  // Nb1s 与 4.U(4.W) 比较：PopCount 结果位宽按输入推断，这里显式给 4 位。
  val XNOR = (Nb1s > 4.U(4.W)) || (Nb1s === 4.U(4.W) && io.video_data(0) === 0.U)
  val q_m = RegInit(0.U(9.W)) // 阶段一结果寄存器 9 位，复位 0；寄存一拍形成流水线
  val diffSize = 4 // diff 的位宽常量 4（Scala 整数）
  // diff：本码字 1 的个数与一半之差的度量，有符号 4 位（-8..7），复位 0。
  // 0.S(4.W) 是有符号数 0；SInt 运算保持符号。
  val diff = RegInit(0.S(diffSize.W))
  // q_m 每像素时钟更新为当前输入的阶段一编码（消隐期也照常更新，
  // 只是输出端改发控制码字，不影响正确性）。
  q_m := Mux(
    XNOR, // 满足同或条件吗
    xnored, // 是：取同或链结果（q_m[8]=0）
    xored // 否：取异或链结果（q_m[8]=1）
  )
  val disparitySize = 4 // disparity 的位宽常量 4
  // disparityReg：历史直流偏差累积，有符号 4 位，复位 0。
  // 正表示已发出的 1 偏多、负表示 0 偏多，阶段二据此决定取反。
  val disparityReg = RegInit(0.S(disparitySize.W))
  // diff = q_m 中 1 的个数减 4。注意 PopCount 数的是 9 位 q_m
  // （含标志位 q_m[8]），且 q_m 是寄存器旧值，所以 diff 实际
  // 对应的是上一个像素的 q_m，与本周期参与编码的 q_m 差一拍，
  // 直流平衡只是近似（见回报说明）。
  diff := PopCount(q_m).asSInt - 4.S
  // 输出寄存器 10 位，复位值为控制码字 1010101011
  // （control_data=11 对应的那个），复位期间输出合法码字。
  val doutReg = RegInit("b1010101011".U(10.W))

  // xorfct：异或链编码。q[0]=d[0]，q[i]=q[i-1] 异或 d[i]（i=1..7），
  // q[8]=1 表示用了异或。解码端 d[i]=q[i] 异或 q[i-1] 即可还原。
  // 这是普通 Scala 函数，展开成组合逻辑（for 循环在 elaboration 时展开）。
  def xorfct(value: UInt): UInt = {
    val vin = VecInit(value.asBools) // 输入 8 位拆成 8 个 Bool 的向量，vin(0) 是最低位
    val res = VecInit(511.U.asBools) // 结果向量 9 位（511=9 位全 1，先给个初值占位）
    res(0) := vin(0) // q[0] 直接等于 d[0]
    for (i <- 1 to 7) { // 逐位链式异或
      res(i) := res(i - 1) ^ vin(i) // q[i] = q[i-1] 异或 d[i]（^ 是按位异或）
    }
    res(8) := 1.U // 标志位：1 表示异或链
    res.asUInt // 9 个 Bool 拼回 UInt 返回
  }

  // xnorfct：同或链编码。q[0]=d[0]，q[i]=非(q[i-1] 异或 d[i])，
  // q[8]=0 表示用了同或。数据中 1 偏多时用它，q 里 1 会变少。
  def xnorfct(value: UInt): UInt = {
    val vin = VecInit(value.asBools) // 输入拆成 8 个 Bool
    val res = VecInit(511.U.asBools) // 结果 9 位占位初值
    res(0) := vin(0) // q[0] = d[0]
    for (i <- 1 to 7) { // 逐位链式同或
      res(i) := !(res(i - 1) ^ vin(i)) // q[i] = 非(q[i-1] 异或 d[i])，即同或
    }
    res(8) := 0.U // 标志位：0 表示同或链
    res.asUInt // 拼回 UInt 返回
  }

  when(io.video_on === false.B) { // 消隐期：发控制码字
    disparityReg := 0.S // 直流偏差清零，下一行有效区重新累计（规范要求）
    doutReg := "b1010101011".U(10.W) // 默认控制码字（control_data=11 时用这个）
    switch(io.control_data) { // 按控制位选码字；switch/is 是 Chisel 的多路分支
      is("b00".U(2.W)) { // 控制位 00
        doutReg := "b1101010100".U(10.W) // 规范控制码字（蓝通道即 hsync=0、vsync=0）
      }
      is("b01".U(2.W)) { // 控制位 01
        doutReg := "b0010101011".U(10.W) // 规范控制码字（hsync=1、vsync=0）
      }
      is("b10".U(2.W)) { // 控制位 10
        doutReg := "b0101010100".U(10.W) // 规范控制码字（hsync=0、vsync=1）
      }
      // 没有 11 的分支：靠上面默认赋值 1010101011 覆盖，
      // Chisel 后赋值覆盖先赋值，is 分支命中时覆盖默认值。
      // 四个码字跳变次数很多（7 次），与像素码字（至多 5 次）
      // 明显不同，显示器靠此区分消隐期与有效期。
    }
  }.otherwise { // 有效区：阶段二直流平衡编码
    when(disparityReg === 0.S || diff === 0.S) { // 历史偏差为 0 或本码字本身平衡：不需纠偏
      when(q_m(8) === false.B) { // q_m[8]=0 是同或链结果
        // 输出 10 拼接 取反的 q_m[7:0]：q_out[9]=1 表示数据已取反，
        // q_out[8]=0 抄 q_m[8]。## 是 Chisel 的位拼接运算符。
        doutReg := "b10".U(2.W) ## ~q_m(7, 0)
        disparityReg := disparityReg - diff // 取反后 1 的个数变化与 diff 反向，偏差减 diff
      }.otherwise { // q_m[8]=1 是异或链结果
        doutReg := "b01".U(2.W) ## q_m(7, 0) // 输出 01 拼接 q_m[7:0] 原样（q_out[9]=0 未取反）
        disparityReg := disparityReg + diff // 原样发出，偏差加 diff
      }
    }.elsewhen((!diff(diffSize - 1) && !disparityReg(disparitySize - 1))
      || (diff(diffSize - 1) && disparityReg(disparitySize - 1))) {
      // diff 与 disparity 同号（最高位是符号位，diff(3)/disparityReg(3)）：
      // 再原样发会让偏差更大，所以必须取反纠偏。
      // 输出 1 拼接 q_m[8] 拼接 取反的 q_m[7:0]（q_out[9]=1 标记取反）。
      doutReg := 1.U(1.W) ## q_m(8) ## ~q_m(7, 0)
      when(q_m(8)) { // 异或链时 q_out[8]=1 本身也贡献一个 1
        disparityReg := disparityReg + 1.S - diff // 偏差更新：加标志位的 1、减取反后的 diff
      }.otherwise { // 同或链时 q_out[8]=0
        disparityReg := disparityReg - diff // 偏差只减 diff
      }
    }.otherwise { // diff 与 disparity 异号：原样发正好能把偏差拉回 0 附近
      doutReg := 0.U(1.W) ## q_m // 输出 0 拼接整个 9 位 q_m（q_out[9]=0 未取反，q_out[8]=q_m[8]）
      when(q_m(8)) { // 异或链
        disparityReg := disparityReg + diff // 偏差加 diff
      }.otherwise { // 同或链
        disparityReg := disparityReg - 1.S + diff // 偏差更新含标志位修正
      }
    }
    // 上面三分支的偏差增减量是规范算法的近似（diff 把标志位
    // q_m[8] 也数进了 1 的个数，且与 q_m 差一拍），
    // 实际效果仍是把偏差约束在小范围内，显示器可正常解码。
  }

  io.TMDS := doutReg // 10 位码字输出（寄存器输出，晚输入数拍）
}

// HDMIDisplay：HDMI 输出顶层组装。
// 数据通路：rgb 24 位拆成红/绿/蓝三路 8 位 -> 三个 TMDS 编码器
// （跑在像素时钟域）-> 三个 10:1 串行化器（跑在 250MHz 串行
// 时钟）-> 差分缓冲 -> 引脚；时钟通道单独串行化一个
// 1111100000 图案，得到占空比 50% 的像素时钟差分信号。
class HDMIDisplay extends Module {
  val io = IO(new Bundle() {
    val rgb = Input(UInt(24.W)) // 像素颜色输入 24 位（R 高 8 位、G 中 8 位、B 低 8 位）
    val x = Output(UInt(16.W)) // 当前列坐标 16 位（10 位零扩展，给 CharacterDisplay）
    val y = Output(UInt(16.W)) // 当前行号 16 位（零扩展）
    val x_next = Output(UInt(16.W)) // 下一列坐标 16 位（顶层未使用）
    val y_next = Output(UInt(16.W)) // 下一行号 16 位（顶层未使用）
    val video_on = Output(Bool()) // 是否在有效显示区（给 CharacterDisplay 做消隐黑屏）

    val TMDSclk_p = Output(Bool()) // HDMI 时钟差分对正端
    val TMDSdata_p = Output(UInt(3.W)) // HDMI 数据差分对正端 3 位（bit2 红、bit1 绿、bit0 蓝）
    val TMDSclk_n = Output(Bool()) // HDMI 时钟差分对负端（与正端反相）
    val TMDSdata_n = Output(UInt(3.W)) // HDMI 数据差分对负端 3 位
  })
  val rgb = io.rgb // 给输入起个短别名，下面拆分时少写 io.
  val pixel_clk = Wire(Bool()) // 像素节拍线（实际被当作时钟用，见下）
  val hsync = Wire(Bool()) // 行同步线（接了但实际未用，见下方说明）
  val vsync = Wire(Bool()) // 场同步线（接了但实际未用）
  val sync = Module(new HDMISync) // 实例化时序发生器

  io.x := sync.io.x // 当前列坐标引出（零扩展到 16 位）
  io.y := sync.io.y // 当前行号引出
  io.x_next := sync.io.x_next // 下一列坐标引出
  io.y_next := sync.io.y_next // 下一行号引出
  io.video_on := sync.io.video_on // 有效区标志引出

  hsync := sync.io.hsync // 行同步接到本地线（后面编码器直接用 sync.io.hsync，此线闲置）
  vsync := sync.io.vsync // 场同步接到本地线（同上闲置）
  pixel_clk := sync.io.p_tick // 像素节拍：每 5 个主时钟一个脉冲，下面当像素时钟用

  // TMDS_PLLVR is a vivado IP core, check it in /verilog/pynq/TMDS_PLLVR.v
  // （TMDS_PLLVR 是 Vivado 的 PLL IP 核，实现在 verilog/pynq/TMDS_PLLVR.v：
  //  输入 25MHz、倍频 40 倍到 1000MHz，再 4 分频得 250MHz 串行时钟、
  //  10 分频得 100MHz 的 clkoutd（本设计未用）。）
  val serial_clk = Wire(Clock()) // 串行时钟线 250MHz，Clock 类型（区别于普通 Bool）
  val pll_lock = Wire(Bool()) // PLL 锁定标志：为真表示输出时钟已稳定
  val tmdspll = Module(new TMDS_PLLVR) // 实例化 PLL 黑盒
  val rst = Wire(Reset()) // 编码器/串行化器的复位线，Reset 类型
  tmdspll.io.clkin := pixel_clk.asClock // PLL 输入 = 像素节拍转成的时钟（25MHz，占空比 20%）
  serial_clk := tmdspll.io.clkout // PLL 输出 250MHz 作串行时钟
  pll_lock := tmdspll.io.lock // 锁定标志引出
  tmdspll.io.reset := reset // PLL 复位接模块自身的 reset（隐含信号）
  rst := ~pll_lock // PLL 未锁定时保持复位，锁定后自动释放（~ 是按位取反）

  val tmds = Wire(UInt(3.W)) // 三通道串行位汇合线 3 位（红绿蓝各一位）
  val tmds_clk = Wire(Bool()) // 时钟通道串行位线
  // withClockAndReset：括号内实例化的模块改用指定时钟和复位。
  // 这里编码器与串行化器都跑在像素时钟域、复位由 PLL 锁定控制；
  // 注意串行化器内部计数实际用的是它自己的 FCLK（250MHz），
  // 像素时钟只作为它名义上的模块时钟（PCLK 输入在内部未用）。
  withClockAndReset(pixel_clk.asClock, rst) {
    val tmds_channel1 = Wire(UInt(10.W)) // 通道 1 码字线（绿）10 位
    val tmds_channel2 = Wire(UInt(10.W)) // 通道 2 码字线（红）10 位
    val tmds_channel0 = Wire(UInt(10.W)) // 通道 0 码字线（蓝+同步）10 位

    val tmds_green = Module(new TMDS_encoder) // 绿色通道编码器
    val tmds_red = Module(new TMDS_encoder) // 红色通道编码器
    val tmds_blue = Module(new TMDS_encoder) // 蓝色通道编码器（兼载同步信号）

    tmds_red.io.video_on := sync.io.video_on // 三个编码器共用有效区标志
    tmds_blue.io.video_on := sync.io.video_on // 消隐期三通道同时改发控制码字
    tmds_green.io.video_on := sync.io.video_on

    // 蓝通道控制位 = vsync 拼接 hsync（## 拼接，vsync 在高位）：
    // 消隐期控制码字就由这两位同步信号选出，显示器从中恢复同步。
    tmds_blue.io.control_data := sync.io.vsync ## sync.io.hsync
    tmds_green.io.control_data := 0.U // 绿通道控制位恒 0（消隐期发固定码字）
    tmds_red.io.control_data := 0.U // 红通道控制位恒 0

    tmds_red.io.video_data := rgb(23, 16) // 红色分量取 rgb 高 8 位
    tmds_blue.io.video_data := rgb(7, 0) // 蓝色分量取 rgb 低 8 位
    tmds_green.io.video_data := rgb(15, 8) // 绿色分量取 rgb 中 8 位

    tmds_channel0 := tmds_blue.io.TMDS // 通道 0 = 蓝（HDMI 标准分配）
    tmds_channel1 := tmds_green.io.TMDS // 通道 1 = 绿
    tmds_channel2 := tmds_red.io.TMDS // 通道 2 = 红

    val serdesBlue = Module(new Oser10Module()) // 蓝通道 10:1 串行化器
    serdesBlue.io.data := tmds_channel0 // 输入蓝通道 10 位码字
    serdesBlue.io.fclk := serial_clk // 快时钟 250MHz，逐位串出

    val serdesGreen = Module(new Oser10Module()) // 绿通道串行化器
    serdesGreen.io.data := tmds_channel1 // 输入绿通道码字
    serdesGreen.io.fclk := serial_clk // 快时钟 250MHz

    val serdesRed = Module(new Oser10Module()) // 红通道串行化器
    serdesRed.io.data := tmds_channel2 // 输入红通道码字
    serdesRed.io.fclk := serial_clk // 快时钟 250MHz

    // 三通道当前串行位拼成 3 位：bit2 红、bit1 绿、bit0 蓝。
    tmds := serdesRed.io.q ## serdesGreen.io.q ## serdesBlue.io.q

    //serdesCLk : 25Mhz ,Why not directly use p_tick?
    //cause Duty Ratio of p_tick is 10% , while which of serdesCLk is 50%
    // （原注释：时钟通道为什么不直接用 p_tick？因为 p_tick 占空比
    //  不是 50%。注：p_tick 实际占空比是 1/5=20%，原注释写的
    //  10% 不准确；结论不变——HDMI 时钟通道需要 50% 占空比的
    //  25MHz 方波，所以把 1111100000 图案串行化得到。）
    val serdesClk = Module(new Oser10Module()) // 时钟通道串行化器
    serdesClk.io.data := "b1111100000".U(10.W) // 固定图案：5 个 1 加 5 个 0，串出即 50% 占空比
    serdesClk.io.fclk := serial_clk // 快时钟 250MHz，10 位串完正好一个像素周期

    tmds_clk := serdesClk.io.q // 时钟通道串行位引出

    // 差分输出缓冲：把单端串行位变成 p/n 差分对。
    // OBUFDS 是 Xilinx 原语的黑盒声明，实现由综合工具提供。
    val buffDiffBlue = Module(new OBUFDS) // 蓝通道差分缓冲
    buffDiffBlue.io.I := tmds(0) // 输入蓝通道串行位
    val buffDiffGreen = Module(new OBUFDS) // 绿通道差分缓冲
    buffDiffGreen.io.I := tmds(1) // 输入绿通道串行位
    val buffDiffRed = Module(new OBUFDS) // 红通道差分缓冲
    buffDiffRed.io.I := tmds(2) // 输入红通道串行位
    val buffDiffClk = Module(new OBUFDS) // 时钟通道差分缓冲
    buffDiffClk.io.I := tmds_clk // 输入时钟通道串行位

    io.TMDSclk_p := buffDiffClk.io.O // 时钟差分正端输出
    io.TMDSclk_n := buffDiffClk.io.OB // 时钟差分负端输出（OB 是反相输出）
    // 数据差分正端 3 位：bit2 红、bit1 绿、bit0 蓝（与 tmds 位序一致）。
    io.TMDSdata_p := buffDiffRed.io.O ## buffDiffGreen.io.O ## buffDiffBlue.io.O
    io.TMDSdata_n := buffDiffRed.io.OB ## buffDiffGreen.io.OB ## buffDiffBlue.io.OB // 数据差分负端 3 位
  }
}

//----------------------------------------
//PLL frequency multiplier using BlackBox
// （用 BlackBox 声明 PLL 倍频器：BlackBox 只声明接口、不写实现，
//  生成 Verilog 时只留一个模块例化，实现由 Vivado IP 的
//  TMDS_PLLVR.v 提供。端口名必须与 IP 的端口完全一致。）
// 输入 25MHz 像素时钟，clkout 输出 250MHz 串行时钟，
// clkoutd 输出 100MHz（未用），lock 指示 PLL 已锁定。
class TMDS_PLLVR extends BlackBox {
  val io = IO(new Bundle {
    val clkin = Input(Clock()) // PLL 输入时钟（像素时钟 25MHz）
    val reset = Input(Reset()) // PLL 复位
    val clkout = Output(Clock()) // PLL 输出一：250MHz 串行时钟
    val clkoutd = Output(Clock()) // PLL 输出二：100MHz（本设计未连接使用）
    val lock = Output(Bool()) // 锁定标志，输出时钟稳定后为真
  })
}

/* OSER10 : serializer 10:1*/
// （10:1 并串转换器：10 位并行输入 D0..D9，在快时钟 FCLK 下
//  轮流把 D0、D1、...、D9 送到输出 Q，低位先行——TMDS 规范
//  正是低位先发。实现就是一个 0..9 计数器加一个十选一选择器，
//  计数器自由运行，不与像素边界显式对齐，靠 PLL 相位与复位
//  释放时机保证码字边界对齐（实际板上可工作）。）
class OSER10 extends Module {
  val io = IO(new Bundle {
    val Q = Output(Bool()) // OSER10 data output signal（串行输出一位）
    val D0 = Input(Bool()) // 并行输入第 0 位（最先发出）
    val D1 = Input(Bool()) // 并行输入第 1 位
    val D2 = Input(Bool()) // 并行输入第 2 位
    val D3 = Input(Bool()) // 并行输入第 3 位
    val D4 = Input(Bool()) // 并行输入第 4 位
    val D5 = Input(Bool()) // 并行输入第 5 位
    val D6 = Input(Bool()) // 并行输入第 6 位
    val D7 = Input(Bool()) // 并行输入第 7 位
    val D8 = Input(Bool()) // 并行输入第 8 位
    val D9 = Input(Bool()) //  OSER10 data input signal（并行输入第 9 位，最后发出）
    val PCLK = Input(Clock()) // Primary clock input signal（像素时钟输入，内部实际未用）
    val FCLK = Input(Clock()) // High speed clock input signal（高速串行时钟 250MHz）
    val RESET = Input(Reset()) // Asynchronous reset input signal,（复位输入）
    //active-high.（高电平有效）
  })
  // 内部逻辑改跑在快时钟 FCLK 上、复位用 RESET：
  // 计数器和输出选择都在 250MHz 域，每周期送出一位。
  withClockAndReset(io.FCLK, io.RESET) {
    val count = RegInit(0.U(4.W)) // 位计数器 0..9，4 位（最大 15 装得下 9），复位 0
    val countnext = Wire(UInt(4.W)) // 计数下一值（组合线）
    // 输出选择：count 是几就输出 D 几。MuxLookup 查表式选择器，
    // 默认值 0.U 在 count 为 10..15 时用（正常计数不会到那里）。
    // D0..D9 是组合输入，码字在像素周期内保持不变，
    // 计数轮一圈正好把 10 位依次送出。
    io.Q := MuxLookup(
      count, // 选择信号：当前位序号
      0.U, // 默认输出 0
      IndexedSeq(
        0.U -> io.D0.asBool, // count=0 输出 D0（asBool 把 1 位 UInt 转 Bool）
        1.U -> io.D1.asBool, // count=1 输出 D1
        2.U -> io.D2.asBool, // count=2 输出 D2
        3.U -> io.D3.asBool, // count=3 输出 D3
        4.U -> io.D4.asBool, // count=4 输出 D4
        5.U -> io.D5.asBool, // count=5 输出 D5
        6.U -> io.D6.asBool, // count=6 输出 D6
        7.U -> io.D7.asBool, // count=7 输出 D7
        8.U -> io.D8.asBool, // count=8 输出 D8
        9.U -> io.D9.asBool // count=9 输出 D9，随后计数回 0 换下一个码字
      )
    )
    // 计数下一值：数到 9 回 0，否则加 1（模 10 计数）。
    countnext := Mux(
      count === 9.U, 0.U, count + 1.U
    )
    count := countnext // 计数器每快时钟推进一位
  }
}

// Oser10Module：OSER10 的封装，把 10 位并行总线拆成 D0..D9
// 十根单线接进去，方便上层按通道例化。clock/reset 是 Chisel
// 模块的隐含信号（当前时钟域的时钟与复位，在 HDMIDisplay 里
// 即像素时钟与 PLL 锁定复位）。
class Oser10Module extends Module {
  val io = IO(new Bundle {
    val q = Output(Bool()) // 串行输出一位
    val data = Input(UInt(10.W)) // 并行输入 10 位码字
    val fclk = Input(Clock()) // Fast clock（快时钟 250MHz）
  })

  val osr10 = Module(new OSER10()) // 实例化并串转换核心
  io.q := osr10.io.Q // 串行输出透传
  osr10.io.D0 := io.data(0) // 码字 bit0 接 D0（最先发出）
  osr10.io.D1 := io.data(1) // 码字 bit1 接 D1
  osr10.io.D2 := io.data(2) // 码字 bit2 接 D2
  osr10.io.D3 := io.data(3) // 码字 bit3 接 D3
  osr10.io.D4 := io.data(4) // 码字 bit4 接 D4
  osr10.io.D5 := io.data(5) // 码字 bit5 接 D5
  osr10.io.D6 := io.data(6) // 码字 bit6 接 D6
  osr10.io.D7 := io.data(7) // 码字 bit7 接 D7
  osr10.io.D8 := io.data(8) // 码字 bit8 接 D8
  osr10.io.D9 := io.data(9) // 码字 bit9 接 D9（最后发出）
  osr10.io.PCLK := clock // 像素时钟接隐含 clock（内部未用，仅满足端口连接）
  osr10.io.FCLK := io.fclk // 快时钟透传
  osr10.io.RESET := reset // 复位接隐含 reset（PLL 未锁定时保持复位）
}

/* lvds output */
// （差分输出缓冲的黑盒声明：OBUFDS 是 Xilinx FPGA 原语，
//  输入单端信号 I，输出一对差分信号 O 与 OB（互为反相），
//  驱动 HDMI 的 TMDS 差分对。实现由综合工具按原语库提供，
//  这里只声明端口，端口名必须与原语一致。）
class OBUFDS extends BlackBox {
  val io = IO(new Bundle {
    val O = Output(Bool()) // 差分正端输出（与 I 同相）
    val OB = Output(Bool()) // 差分负端输出（与 I 反相）
    val I = Input(Bool()) // 单端串行位输入
  })
}
//-----------------------------------------


//-----------------------------------------
