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
 * BCD2Segments：Basys3 四位数码管的段码译码器（纯组合逻辑，无时钟、无寄存器）。
 *
 * 作用：输入一个 4 位数 bcd，输出 8 位段码 segs，决定当前被点亮的那一位
 * 数码管的每个笔画段亮还是灭。它只负责“显示什么字形”，不负责“点亮哪一位”：
 * 选位由 OnboardDigitDisplay 产生的 digit_mask 轮流拉低一位阳极完成，
 * 选哪 4 位数送进来由 SegmentMux 完成，本模块在 SegmentMux 内部被实例化。
 *
 * 段码位序（由下面 16 个常数反推，是理解本文件的关键）：
 *   segs[7]=DP（小数点） segs[6]=A（上横） segs[5]=B（右上竖） segs[4]=C（右下竖）
 *   segs[3]=D（下横）    segs[2]=E（左下竖） segs[1]=F（左上竖） segs[0]=G（中横）
 * Basys3 数码管是共阳极、低电平有效：某位为 0 该段亮，为 1 该段灭。
 * 例：数字 0 要亮 A、B、C、D、E、F，灭 G 和 DP，
 *     按 DP,A,B,C,D,E,F,G 排列就是 1,0,0,0,0,0,0,1，即 b10000001，与代码一致。
 * 注意顶层引脚顺序在 vivado/basys3/basys3.xdc 里约束
 * （io_segs[0] 接 U7、io_segs[6] 接 W7、io_segs[7] 接 V7）；
 * 上板时应按 Basys3 原理图核对 segs[6] 是否真的落到 A 段、segs[0] 是否落到 G 段，
 * 若引脚顺序与这里的位序相反，显示字形会被镜像置换（A 与 G、B 与 F、C 与 E 互换）。
 *
 * 名字叫 BCD，实际是十六进制译码：0-9 显示数字，10-15 显示 A、b、C、d、E、F。
 * 因为 Top 里送进来的 numbers 是内存调试读数的 16 位半字，按十六进制逐位显示最方便。
 * 一个细节：0-9 的 DP 位（最高位）为 1 即小数点灭，而 10-15 的最高位为 0，
 * 即显示 A-F 时小数点会亮；SYSULogo 的 S、Y、U 段码同样带亮的小数点。
 *
 * 可能的验收问题：
 * 1. 为什么段码里 0 表示亮、1 表示灭？——共阳极数码管阳极接高电平，
 *    阴极段引脚拉低才有电流流过该段，所以低电平有效。
 * 2. 输入 5 时哪些段亮？——A、F、G、C、D 亮，B、E、DP 灭，段码 b10100100。
 * 3. 这个模块有时序吗？——没有，MuxLookup 是组合查找表，输入变输出立刻变；
 *    显示的稳定性靠 digit_mask 每个数位保持约 0.65ms，远长于组合延迟。
 * 4. 默认值 0xFF 什么时候用到？——4 位输入的 16 种取值已全部列出，实际用不到，
 *    只是给 MuxLookup 一个“全灭”的兜底，避免生成锁存器式的不确定输出。
 */

package board.basys3 // Basys3 板级支持包，与 Top、SegmentMux 等同包，可直接互相实例化

import chisel3._ // Chisel 基础类型：Module、IO、Bundle、UInt、Wire 等
import chisel3.util._ // 工具函数，这里用 MuxLookup 做查表译码

class BCD2Segments extends Module { // 继承 Module 即成为一个硬件模块，隐含 clock/reset 端口（本模块不用）
  val io = IO(new Bundle { // 对外接口
    val bcd = Input(UInt(4.W)) // 输入：要显示的 4 位数，取值 0-15
    val segs = Output(UInt(8.W)) // 输出：8 位段码，直接经 Top 送到数码管段引脚
  })

  val bcd = io.bcd // 给输入起个短名，下面查表时少写 io. 前缀（纯别名，不产生硬件）
  val segs = Wire(UInt(8.W)) // 中间线：先把查表结果接到这里，最后再赋给输出口

  // MuxLookup(选择信号, 默认值, 键值对表)：bcd 等于某个键时输出对应段码，都不匹配输出默认值。
  // 每行行尾注明亮的段（低电平有效，0 亮 1 灭），位序 DP,A,B,C,D,E,F,G。
  segs := MuxLookup(
    bcd, // 用输入的 4 位数做查表索引
    0xFF.U, // 默认全 1 = 所有段和小数点都灭（兜底，正常不会走到）
    IndexedSeq(
      0.U -> "b10000001".U, // 0：亮 A B C D E F，灭 G、DP
      1.U -> "b11001111".U, // 1：只亮右侧 B C 两竖
      2.U -> "b10010010".U, // 2：亮 A B G E D，灭 C、F、DP
      3.U -> "b10000110".U, // 3：亮 A B C D G，灭 E、F、DP
      4.U -> "b11001100".U, // 4：亮 F G B C，灭 A、D、E、DP
      5.U -> "b10100100".U, // 5：亮 A F G C D，灭 B、E、DP
      6.U -> "b10100000".U, // 6：亮 A F E D C G，灭 B、DP
      7.U -> "b10001111".U, // 7：亮 A B C，灭 D、E、F、G、DP
      8.U -> "b10000000".U, // 8：七段全亮，只灭 DP
      9.U -> "b10000100".U, // 9：亮 A B C D F G，灭 E、DP
      10.U -> "b00001000".U, // A：亮 A B C E F G 和 DP，灭 D（十六进制 A，小数点亮）
      11.U -> "b01100000".U, // b：亮 C D E F G 和 DP，灭 A、B（小写 b，避免和 8 混淆）
      12.U -> "b00110001".U, // C：亮 A D E F 和 DP，灭 B、C、G
      13.U -> "b01000010".U, // d：亮 B C D E G 和 DP，灭 A、F（小写 d，避免和 0 混淆）
      14.U -> "b00110000".U, // E：亮 A D E F G 和 DP，灭 B、C
      15.U -> "b00111000".U, // F：亮 A E F G 和 DP，灭 B、C、D
    )
  )

  io.segs := segs // 把查表结果送到输出口（组合直通，无寄存）
}
