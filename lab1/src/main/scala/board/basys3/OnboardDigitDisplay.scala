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
 * OnboardDigitDisplay：Basys3 四位数码管的选位（扫描）发生器。
 *
 * 背景：Basys3 的四位数码管共用同一组 8 根段线（segs），每位有一根独立的
 * 阳极选位线 digit_mask[3:0]（xdc 里分别接 W4、V4、U4、U2），低电平有效：
 * 哪一位的 mask 为 0，哪一位就被点亮，显示段线当前给出的字形。
 * 所以四位不能同时显示不同数字，只能轮流点亮：每位点一小段时间，
 * 切换够快时靠人眼视觉暂留看起来像四位同时亮，这就是动态扫描。
 * 本模块只产生 digit_mask，不产生段码；段码由 SegmentMux（显示数字）或
 * SYSULogo（显示 SYSU 字样）根据同一个 digit_mask 给出，Top 里二选一送出。
 *
 * 时钟与复位：用顶层隐含的板载时钟（Basys3 晶振 100MHz，xdc 约束在 W5 引脚）
 * 和隐含复位（xdc 里 reset 接 U18 中央按键）。两个寄存器都用 RegInit，
 * 复位后 counter=0、digit_mask=b0111（最左一位先亮）。
 *
 * 刷新频率推导（魔法数 16 位计数器）：
 *   counter 是 16 位，每拍加 1，从 0 数到 65535 再溢出回 0，
 *   所以 counter===0 每 65536 拍出现一次，即每 65536 拍换一位。
 *   100MHz 下换位间隔 = 65536 / 100MHz = 0.65536ms；
 *   四位轮完一圈 = 4 × 0.65536ms ≈ 2.62ms，
 *   即每位刷新率 ≈ 100MHz / (65536 × 4) ≈ 381Hz，远高于人眼闪烁感知阈值，
 *   每位占空比 25%（四位轮流），亮度约为常亮的四分之一。
 * 若计数器位宽改小，扫描更快但每位点亮时间更短、更暗且开关损耗更大；
 * 改大则可能看出闪烁。16 位是 100MHz 下的常用折中。
 *
 * digit_mask 的轮转序列（0 的位置即被点亮的位）：
 *   b0111（最左）→ b1110（最右）→ b1101 → b1011 → 回到 b0111 …
 * 注意顺序不是从左到右依次扫，而是复位初值 b0111 左移一位得到 b1110，
 * 之后 0 逐位左移。所以上电第一拍 counter=0 就先跳到 b1110，
 * 最左一位的首次点亮时间极短，之后每位等长，肉眼无感。
 *
 * 可能的验收问题：
 * 1. 为什么 digit_mask 里只有一个 0？——四位共用段线，同一时刻只能点亮一位，
 *    否则四位会显示同一个字形；轮流点亮靠视觉暂留拼成四位显示。
 * 2. 扫描频率怎么算？——每 2^16 个时钟换一位，100MHz 下每位约 381Hz 刷新，
 *    推导见上。
 * 3. digit_mask 下一位怎么算的？——循环左移：左移一位再把移出的最高位补回最低位，
 *    保证那个唯一的 0 在四位里轮转、永不丢失也不会变成两个 0。
 */

package board.basys3 // Basys3 板级支持包

import chisel3._ // Chisel 基础类型：Module、IO、RegInit、when 等

class OnboardDigitDisplay extends Module { // 数码管选位扫描模块，时钟/复位由顶层隐含传入
  val io = IO(new Bundle { // 对外接口只有一个输出
    val digit_mask = Output(UInt(4.W)) // 4 位选位掩码，低有效，恰有一位为 0，经 Top 送数码管阳极引脚
  })

  val counter = RegInit(UInt(16.W), 0.U) // 16 位分频计数器，复位为 0；数满 65536 拍溢出回 0
  val digit_mask = RegInit(UInt(4.W), "b0111".U) // 选位寄存器，复位初值 b0111 = 最左一位（bit3）被选中

  counter := counter + 1.U // 每拍无条件加 1（16 位宽，65535 加 1 自动溢出为 0）
  when(counter === 0.U) { // 计数器回零的那一拍（每 65536 拍一次）才换位，其余时间保持当前位点亮
    // 循环左移一位：(digit_mask << 1) 把唯一的 0 左移一位，
    // 再加 digit_mask(3) 把移出的最高位补到最低位；
    // 结果赋回 4 位寄存器时高位自动截断，于是 0 在四位间轮转：
    // b0111→b1110→b1101→b1011→b0111。注意是加法不是或运算，
    // 但因为左移后最低位必为 0，加 digit_mask(3) 与或运算等价。
    digit_mask := (digit_mask << 1.U).asUInt + digit_mask(3)
  }
  io.digit_mask := digit_mask // 输出当前选位；SegmentMux/SYSULogo 用同一掩码决定送哪位的段码
}
