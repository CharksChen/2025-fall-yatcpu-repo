// Copyright 2022 Howard Lau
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
 * ================= 文件总览：字符显示（文本模式显存 + 字库渲染） =================
 * 角色：把一块“字符显存”渲染成像素。屏幕 640x480，每个字符占
 *       8x16 像素，于是横 80 列、纵 30 行，共 2400 个字符格。
 *       CPU 往显存里写 ASCII 码，本模块根据当前扫描坐标 x/y
 *       查出该格的字符、再去 FontROM 查字形点阵，输出黑白像素。
 *       没有光标、没有颜色属性、没有硬件滚动，就是最简文本模式。
 * 与 CPU 总线的连接：io.bundle 是 RAMBundle（定义在 Memory.scala，
 *       方向以“外设”为基准，CPU 侧用 Flipped 翻转后 <> 连接）。
 *       顶层 Top.scala 用地址最高 3 位 deviceSelect 选设备，
 *       显示器是 1（即 0x2000_0000 段），选中时把 CPU 总线接到这里。
 * MMIO 映射：整个地址空间就是显存本身，没有控制寄存器。
 *       显存按字节编址：第 row 行第 col 列的字符在偏移 row*80+col 处，
 *       一字节一个 ASCII 码；底层 BlockRAM 以 32 位字存储，
 *       一字装 4 个字符（小端：第 0 个字符在最低字节），
 *       CPU 用 sb 写单字节时靠 write_strobe 字节选通只改那一字节，
 *       也可以用 sw 一次写 4 个字符、读回校验。显存共 2400 字节
 *       = 600 个字。注意 bundle.address 原样传给 BlockRAM，
 *       BlockRAM 内部右移 2 位变字地址，超出 600 的高位地址会被
 *       存储器地址口截断，软件应只访问 0..2399 的偏移范围。
 * 输入输出：x/y/video_on 来自 VGADisplay 或 HDMIDisplay 的时序
 *       发生器（当前扫描坐标与是否在有效区）；rgb 是 24 位像素
 *       颜色输出，字形笔画处为白 0xFFFFFF、其余为黑 0x000000，
 *       送 VGA 引脚或 HDMI 编码器。x/y 是 16 位，实际只用到低 10 位。
 * 渲染流水线：坐标 -> 字符格(row,col) -> 显存读字符码 -> FontROM
 *       读该字符当前行的 8 位点阵 -> 按 x 的低 3 位选一位 -> rgb。
 *       显存和字库都是同步读存储器，各有一周期延迟，而坐标每
 *       4 或 5 个主时钟才推进一像素，所以像素数据只比坐标晚
 *       2 个主时钟（不到一像素），画面至多有极轻微的水平偏移。
 * 可能的验收问题：
 *   Q1 一屏能显示多少字符？A：640/8=80 列，480/16=30 行，共 2400 个。
 *   Q2 CPU 怎么往屏幕写一个字符？A：往显存偏移 row*80+col 处
 *      写该字符的 ASCII 码（sb 字节写），下一帧扫描到就显示。
 *   Q3 字符码为什么减 31 再查字库？A：字库第 0 号是空白、
 *      第 1 号是空格(ASCII 32)，所以下标 = ASCII-31；
 *      小于 32 的控制字符统一映射到 0 号空白，不显示。
 *   Q4 为什么显存要两个读口？A：CPU 读口（bundle）与显示扫描
 *      读口（debug_read）分开，扫描取字不打扰 CPU 读写显存。
 */

package peripheral // 本文件属于 peripheral 包

import chisel3.util.{MuxLookup, log2Up} // 只引需要的两个工具：查表选择器、向上取整 log2
import chisel3.{Bool, Bundle, Module, Mux, Output, UInt, Wire, _} // Chisel 基础类型（显式列出加通配）
import peripheral.ScreenInfo.{DisplayHorizontal, DisplayVertical} // 引入本文件下方定义的屏幕尺寸常量
import riscv.Parameters // CPU 参数：WordSize=4（32 位数据总线每字 4 字节）等

// GlyphInfo：字形（glyph）尺寸常量。object 是 Scala 单例，
// 这里的 val 都是生成硬件时就定死的整数，不是硬件寄存器。
object GlyphInfo {
  val glyphWidth = 8 // 每个字符宽 8 像素（正好一字节点阵一行）
  val glyphHeight = 16 // 每个字符高 16 像素（点阵共 16 行）
  // ASCII printable characters start from here
  // （可打印 ASCII 从空格开始；空格在字库中的下标是 1，
  //  0 号留给空白/不可打印字符。注：此常量实际未被引用，
  //  下面的 ch-31 换算与它等价。）
  val spaceIndex = 1
}

// ScreenInfo：屏幕有效显示区尺寸。VGADisplay/HDMIDisplay 的时序
// 发生器也引用这里，保证三处对 640x480 的认识一致。
object ScreenInfo {
  val DisplayHorizontal = 640 // 有效区宽 640 像素
  val DisplayVertical = 480 // 有效区高 480 像素
}

// CharacterBufferInfo：由屏幕和字形尺寸推导出的字符网格参数，
// 全部是编译期整数运算。
object CharacterBufferInfo {
  val CharCols = DisplayHorizontal / GlyphInfo.glyphWidth // 列数 = 640/8 = 80
  val CharRows = DisplayVertical / GlyphInfo.glyphHeight // 行数 = 480/16 = 30
  val Chars = CharCols * CharRows // 字符总数 = 80x30 = 2400，即显存字节数
}

// CharacterDisplay：字符显存 + 渲染逻辑。
// 内部两个存储器：mem 是显存 BlockRAM（CPU 可读写、扫描可读），
// font_rom 是只读字库（见 FontROM.scala）。
class CharacterDisplay extends Module {
  val io = IO(new Bundle() {
    val bundle = new RAMBundle() // CPU 总线：写显存、读显存都走它

    val x = Input(UInt(16.W)) // 当前扫描列坐标（来自 VGA/HDMI 时序发生器），16 位
    val y = Input(UInt(16.W)) // 当前扫描行坐标，16 位
    val video_on = Input(Bool()) // 当前坐标是否在 640x480 有效区内

    val rgb = Output(UInt(24.W)) // 像素颜色输出 24 位（R/G/B 各 8 位），本模块只输出黑或白
  })

  // 显存：BlockRAM 容量参数以“字”为单位，2400 字节 / 每字 4 字节
  // = 600 字。BlockRAM 内部是 SyncReadMem 同步读存储器，
  // 带字节写选通，综合工具会把它映射成 FPGA 的 Block RAM。
  val mem = Module(new BlockRAM(CharacterBufferInfo.Chars / Parameters.WordSize))
  mem.io.write_enable := io.bundle.write_enable // CPU 写使能直通显存
  mem.io.write_data := io.bundle.write_data // CPU 写数据（32 位）直通
  mem.io.write_address := io.bundle.address // CPU 写地址（字节地址）直通，BlockRAM 内右移 2 位变字地址
  mem.io.write_strobe := io.bundle.write_strobe // 字节选通（4 位，每位管一字节）直通，sb 只置位目标字节
  mem.io.read_address := io.bundle.address // CPU 读地址与写地址共用总线地址
  io.bundle.read_data := mem.io.read_data // 显存读出数据回送 CPU（同步读，晚一周期）

  // 字库 ROM：输入字符下标和字形行号，输出该行 8 位点阵。
  val font_rom = Module(new FontROM)
  // 当前像素属于第几行字符：y 除以字高 16。log2Up(16)=4，
  // 右移 4 位即除以 16，比除法器便宜得多；asUInt 把移位结果转回 UInt。
  val row = (io.y >> log2Up(GlyphInfo.glyphHeight)).asUInt
  // 当前像素属于第几列字符：x 除以字宽 8，log2Up(8)=3，右移 3 位。
  val col = (io.x >> log2Up(GlyphInfo.glyphWidth)).asUInt
  // 字符在显存中的字节下标 = row*80 + col（行优先，与 CPU 写显存的偏移一致）。
  // 这里有一个硬件乘法器（row 乘常数 80），综合时会优化成移位加法。
  val char_index = (row * CharacterBufferInfo.CharCols.U) + col
  // 字内字节偏移：char_index 的低 2 位，决定取 32 位字中的哪一字节。
  val offset = char_index(1, 0)
  val ch = Wire(UInt(8.W)) // 当前字符格的 ASCII 码，8 位组合线（下面由 MuxLookup 驱动）

  // 显示扫描专用读口：把 char_index 当“地址”送进去，BlockRAM
  // 内部同样右移 2 位，所以实际读的是 char_index/4 号字，
  // 正好包含目标字符的那一字；再用 offset 选字节（见下）。
  // 用独立读口是为了不与 CPU 的 bundle 读口抢存储器。
  mem.io.debug_read_address := char_index
  // 按 offset 从 32 位字里选出目标字节（小端序）：
  // offset 0 取最低字节 [7:0]，1 取 [15:8]，2 取 [23:16]，3 取 [31:24]。
  // MuxLookup(选择信号, 默认值, 键值对表) 是查表式多路选择器。
  ch := MuxLookup(
    offset, // 选择信号：字内偏移 0..3
    0.U, // 默认值（offset 只有 2 位，四种情况全覆盖，默认值实际用不到）
    IndexedSeq(
      0.U -> mem.io.debug_read_data(7, 0).asUInt, // 第 0 个字符在最低字节
      1.U -> mem.io.debug_read_data(15, 8).asUInt, // 第 1 个字符
      2.U -> mem.io.debug_read_data(23, 16).asUInt, // 第 2 个字符
      3.U -> mem.io.debug_read_data(31, 24).asUInt // 第 3 个字符在最高字节
    )
  )
  // 字符码换算成字库下标：可打印字符（ASCII>=32）减 31，
  // 使空格(32)对应字库 1 号、'A'(65)对应 34 号、'~'(126)对应 95 号；
  // 控制字符（<32，含显存复位后的 0）统一映射到 0 号空白字形。
  // Mux(条件, 真值, 假值) 二选一。注意 glyph_index 端口只有 7 位，
  // ch 大于 158 时 ch-31 会超出 7 位被截断（扩展 ASCII 显示会错位）。
  font_rom.io.glyph_index := Mux(ch >= 32.U, ch - 31.U, 0.U)
  // 字形行号 = y 的低 4 位，即当前像素在 16 行字形中的第几行（0..15）。
  // log2Up(16)-1 = 3，所以取 y(3,0)。
  font_rom.io.glyph_y := io.y(log2Up(GlyphInfo.glyphHeight) - 1, 0)

  // White if pixel_on and glyph pixel on
  // （在有效区且字形该像素为笔画时输出白色，否则黑色。）
  // 字形列号 = x 的低 3 位（0..7），即当前像素在 8 列字形中的第几列。
  // log2Up(8)-1 = 2，所以取 x(2,0)。点阵字节的 bit0 是最左列
  // （FontROM 打包时左列放低位），所以直接用 glyph_x 当位下标。
  val glyph_x = io.x(log2Up(GlyphInfo.glyphWidth) - 1, 0)
  // 最终像素：video_on 为真且点阵该位为 1 时输出白 0xFFFFFF，
  // 否则输出黑 0。消隐区强制黑屏，符合 VGA/HDMI 规范。
  // glyph_pixel_byte(glyph_x) 是按动态下标取一位，生成 8 选 1 选择器。
  io.rgb := Mux(io.video_on && font_rom.io.glyph_pixel_byte(glyph_x), 0xFFFFFF.U, 0.U)
}
