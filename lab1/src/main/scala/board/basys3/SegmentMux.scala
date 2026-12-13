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
 * SegmentMux：Basys3 四位数码管的扫描复用器，把一个 16 位数按十六进制显示出来。
 *
 * 背景：四位数码管共用一组段线，同一时刻只能点亮一位（见 OnboardDigitDisplay）。
 * 本模块的任务是：根据当前选位 digit_mask，从 16 位输入 numbers 里挑出
 * 对应的那 4 位（一个十六进制数字），送 BCD2Segments 译成段码输出。
 * 数位与掩码的对应（digit_mask 低有效，0 的位置即点亮位，左高右低）：
 *   b0111（最左）  → numbers[15:12] 最高位十六进制数字
 *   b1011（左二）  → numbers[11:8]
 *   b1101（左三）  → numbers[7:4]
 *   b1110（最右）  → numbers[3:0]   最低位（走默认值）
 * 在 Top 里 numbers 接的是 io.led，即拨码开关选中的内存调试读数半字，
 * 所以数码管和 LED 显示的是同一个 16 位值，数码管是它的十六进制读法。
 *
 * 刷新频率：由 OnboardDigitDisplay 的 16 位计数器决定，
 * 每 65536 个板载时钟换一位。Basys3 板载时钟 100MHz 时，
 * 每位点亮 65536/100MHz ≈ 0.655ms，四位一圈约 2.62ms，
 * 每位刷新率约 381Hz，远高于闪烁阈值；每位占空比 25%。
 * 本模块内部的 digit 寄存器在每个时钟沿都按当前掩码更新，
 * 所以换位后至多晚一个时钟（10ns）段码就跟上，相对 0.655ms 的点亮时间可忽略，
 * 不会出现明显串位（ghosting）。
 *
 * 一个时序细节：digit 是寄存器而不是组合线，段码比 digit_mask 晚一拍对齐。
 * 若改成组合直通也能工作；用寄存器相当于给段码路径加一级寄存，
 * 输出更干净，代价是上面说的一拍延迟。
 *
 * 可能的验收问题：
 * 1. 为什么 numbers 是 16 位、每位只取 4 位？——四位数码管每位显示一个
 *    十六进制数字（4 位），四位正好拼一个 16 位半字，与 LED 的 16 位显示对应。
 * 2. 扫描刷新率多少、怎么算？——约 381Hz/位：100MHz 除以 65536 再除以 4 位，
 *    推导见上；计数器在 OnboardDigitDisplay 里，本模块只跟随掩码选数。
 * 3. digit_mask 是非法值（比如全 1）会怎样？——落到默认值，显示 numbers[3:0]，
 *    但此时没有一位阳极被拉低，实际什么都不亮，无害。
 * 4. 为什么显示十六进制而不是十进制？——输入是内存原始半字，
 *    十六进制与二进制位段一一对应、无需除法电路做 BCD 转换，调试最方便。
 */

package board.basys3 // Basys3 板级支持包

import chisel3._ // Chisel 基础类型：Module、IO、RegInit 等
import chisel3.util._ // 工具函数，这里用 MuxLookup 按选位挑数位

class SegmentMux extends Module { // 扫描复用模块，时钟/复位由顶层隐含传入（digit 寄存器用）
  val io = IO(new Bundle { // 对外接口
    val digit_mask = Input(UInt(4.W)) // 输入：当前选位掩码，来自 OnboardDigitDisplay（经 Top 转发）
    val numbers = Input(UInt(16.W)) // 输入：要显示的 16 位数，Top 里接 io.led（内存调试半字）
    val segs = Output(UInt(8.W)) // 输出：当前位数字的 8 位段码，低有效，经 Top 送数码管段引脚
  })


  val digit = RegInit(UInt(4.W), 0.U) // 当前位要显示的 4 位数字（寄存一拍，复位为 0）
  val bcd2segs = Module(new BCD2Segments) // 实例化段码译码器：4 位数字进、8 位段码出

  bcd2segs.io.bcd := digit // 把挑出的当前位数字送译码器
  io.segs := bcd2segs.io.segs // 译码结果直接作为本模块段码输出
  // 按选位掩码从 numbers 里挑对应的 4 位，存入 digit 寄存器，下一拍段码随之更新。
  digit := MuxLookup(
    io.digit_mask, // 查表索引：当前点亮的是哪一位
    io.numbers(3, 0), // "b1110".U：最右一位显示最低 4 位；非法掩码也落到这里兜底
    IndexedSeq(
      "b1101".U -> io.numbers(7, 4), // 左起第三位显示次低 4 位
      "b1011".U -> io.numbers(11, 8), // 左起第二位显示次高 4 位
      "b0111".U -> io.numbers(15, 12) // 最左一位显示最高 4 位
    )
  )
}
