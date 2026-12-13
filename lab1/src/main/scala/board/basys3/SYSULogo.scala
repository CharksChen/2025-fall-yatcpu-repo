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

/*
 * SYSULogo：让 Basys3 四位数码管显示 “SYSU” 字样的段码发生器（纯组合逻辑）。
 *
 * 工作方式与 SegmentMux 相同：四位共用段线、靠 digit_mask 轮流选位，
 * 本模块根据当前选中的是哪一位，输出该位应显示字母的段码。
 * 选位顺序与位置对应关系（digit_mask 低有效，0 的位置即点亮位）：
 *   b0111 = 最左一位 → S（走默认值）
 *   b1011 = 左起第二位 → Y
 *   b1101 = 左起第三位 → S（走默认值）
 *   b1110 = 最右一位 → U
 * 从左到右读正好是 S-Y-S-U。两个 S 共用默认值，所以查表只列 Y 和 U 两项；
 * 任何非法掩码（不止一个 0 等）也落到默认值显示 S，不会输出不确定值。
 *
 * 段码位序与 BCD2Segments 相同：segs[7]=DP、[6]=A、[5]=B、[4]=C、
 * [3]=D、[2]=E、[1]=F、[0]=G，共阳极低电平有效（0 亮 1 灭）。
 * 三个字母的笔画：S 亮 A、C、D、F、G（与数字 5 同形）；U 亮 B、C、D、E、F；
 * Y 亮 B、C、D、F、G（上半两竖加中横再加下横，七段管能拼出的最接近 Y 的形状）。
 * 注意三个段码的最高位（DP）都是 0，即每个字母的小数点都会亮，
 * 与 BCD2Segments 里 10-15 显示 A-F 时小数点亮是同一风格。
 *
 * 在 Top 中的用法：16 个拨码开关全为 0 时，io.segs 选本模块输出显示 SYSU；
 * 只要有任一开关拨上，就改选 SegmentMux 显示内存调试读数的十六进制值。
 *
 * 可能的验收问题：
 * 1. 为什么查表里没有 S？——两个 S 位（b0111、b1101）都走 MuxLookup 的默认值，
 *    省一项也顺带兜底非法掩码。
 * 2. 字母和数位怎么对齐？——digit_mask 由 OnboardDigitDisplay 轮转产生，
 *    本模块按掩码查表，扫描到哪一位就送哪一位字母的段码，靠视觉暂留拼成 SYSU。
 * 3. 为什么每个字母带小数点？——段码最高位 DP 为 0、低有效，所以小数点亮；
 *    这是原作者的编码风格，改成 1 即可熄灭，但本文件只加注释不动代码。
 */

package board.basys3 // Basys3 板级支持包

import chisel3._ // Chisel 基础类型：Module、IO、Bundle、UInt 等
import chisel3.util._ // 工具函数，这里用 MuxLookup 按选位查段码

class SYSULogo extends Module { // 纯组合模块，隐含 clock/reset 端口不使用
  val io = IO(new Bundle { // 对外接口
    val digit_mask = Input(UInt(4.W)) // 输入：当前选位掩码，来自 OnboardDigitDisplay（经 Top 转发）
    val segs = Output(UInt(8.W)) // 输出：当前位字母的 8 位段码，低有效，位序 DP,A,B,C,D,E,F,G
  })

  // 按选位掩码查表输出段码；默认 S，覆盖最左（b0111）和左起第三位（b1101）两个 S 位。
  io.segs := MuxLookup(
    io.digit_mask, // 查表索引：当前点亮的是哪一位
    "b00100100".U, // "b0111".U, "b1101".U -> S：亮 A C D F G 和 DP，灭 B、E（与数字 5 同形加小数点）
    IndexedSeq(
      "b1011".U -> "b01000100".U, // Y：左起第二位，亮 B C D F G 和 DP，灭 A、E
      "b1110".U -> "b01000001".U, // U：最右一位，亮 B C D E F 和 DP，灭 A、G
    )
  )
}
