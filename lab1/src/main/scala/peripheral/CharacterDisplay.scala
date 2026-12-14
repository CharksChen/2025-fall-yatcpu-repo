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

package peripheral

import chisel3.util.{MuxLookup, log2Up}
import chisel3.{Bool, Bundle, Module, Mux, Output, UInt, Wire, _}
import peripheral.ScreenInfo.{DisplayHorizontal, DisplayVertical}
import riscv.Parameters

// 本文件同时定义全工程共用的显示常量：字形尺寸、可见区尺寸、字符网格尺寸，
// VGADisplay/HDMIDisplay/FontROM 都引用这里，避免各处写死 640/480/8/16。
// 数据流：CPU 写字符缓冲 -> 扫描坐标定位字符 -> FontROM 查点阵 -> 输出 rgb。
object GlyphInfo {
  val glyphWidth = 8 // 每字形 8x16 像素
  val glyphHeight = 16
  val spaceIndex = 1 // 可打印 ASCII 从空格(32)起，映射到 1 号字形
}

// 可见区（有效像素区）尺寸；含消隐区的总行长/帧高由时序发生器另行加上前后肩与同步脉冲。
object ScreenInfo {
  val DisplayHorizontal = 640 // 可见区 640x480
  val DisplayVertical = 480
}

// 字符网格：640/8=80 列、480/16=30 行，共 2400 个字符，即字符缓冲的逻辑容量（字节）。
object CharacterBufferInfo {
  val CharCols = DisplayHorizontal / GlyphInfo.glyphWidth // 80 列 x 30 行
  val CharRows = DisplayVertical / GlyphInfo.glyphHeight
  val Chars = CharCols * CharRows
}

// 字符显示：CPU 经 RAMBundle 把 ASCII 码写进字符缓冲（每字 1 字节，4 字打包成一字宽）；
// 扫描时按像素坐标 x/y 找到对应字符，查 FontROM 点阵，亮点输出白色、其余黑色。
// x/y/video_on 来自 VGADisplay/HDMIDisplay，rgb 送回显示通路。
// 接口分两侧：bundle 是 MMIO 从口（CPU 读写字符缓冲，地址为缓冲内字节地址，
// write_strobe 支持 sb 只写单个字符）；x/y/video_on 是扫描侧输入，rgb 是像素输出。
// 注意缓冲与 FontROM 都是同步读，扫描取字存在一拍延迟，顶层靠坐标提前量对齐。
// 本模块只做黑白两色：字形点亮处白色，其余（含消隐期）黑色。
class CharacterDisplay extends Module {
  val io = IO(new Bundle() {
    val bundle = new RAMBundle()

    val x = Input(UInt(16.W))
    val y = Input(UInt(16.W))
    val video_on = Input(Bool())

    val rgb = Output(UInt(24.W))
  })

  // 字符缓冲：2400 字节按 4 字节打包成 600 个字存储。CPU 口负责读写（回读供软件校验），
  // debug 读口被借作扫描取字口，两口独立，扫描不打扰 CPU 访问，反之亦然。
  // 写通路整组直连 bundle，字节掩码 write_strobe 原样下传给 BlockRAM。
  val mem = Module(new BlockRAM(CharacterBufferInfo.Chars / Parameters.WordSize)) // 字符缓冲，第二读口供扫描取字
  mem.io.write_enable := io.bundle.write_enable
  mem.io.write_data := io.bundle.write_data
  mem.io.write_address := io.bundle.address
  mem.io.write_strobe := io.bundle.write_strobe
  mem.io.read_address := io.bundle.address
  io.bundle.read_data := mem.io.read_data


  // 扫描定位：像素坐标除以字形宽高得字符行列（右移实现，字形尺寸恰为 2 的幂），
  // char_index = row*80+col 是字符在缓冲中的字节序号，低 2 位即字内字节偏移。
  val font_rom = Module(new FontROM)
  val row = (io.y >> log2Up(GlyphInfo.glyphHeight)).asUInt // 像素坐标右移即除以字形高/宽，得字符行列
  val col = (io.x >> log2Up(GlyphInfo.glyphWidth)).asUInt
  val char_index = (row * CharacterBufferInfo.CharCols.U) + col
  val offset = char_index(1, 0) // 该字符在打包字中的字节位置（小端）
  val ch = Wire(UInt(8.W))

  // debug 口地址传 char_index，BlockRAM 内部右移 2 转成字地址，读回含该字符的整字，
  // 再按 offset（小端序）用 MuxLookup 选出目标字节 ch。
  mem.io.debug_read_address := char_index
  ch := MuxLookup(
    offset,
    0.U,
    IndexedSeq(
      0.U -> mem.io.debug_read_data(7, 0).asUInt,
      1.U -> mem.io.debug_read_data(15, 8).asUInt,
      2.U -> mem.io.debug_read_data(23, 16).asUInt,
      3.U -> mem.io.debug_read_data(31, 24).asUInt
    )
  )
  // 字形下标与行内行号：glyph_y 取 y 的低 4 位，即当前像素在字形内的第几行；
  // FontROM 返回该行 8 个像素位，下一行再由 glyph_x 选其中一位。
  font_rom.io.glyph_index := Mux(ch >= 32.U, ch - 31.U, 0.U) // 空格 32 对应 1 号字形，32 以下无字形用 0 号
  font_rom.io.glyph_y := io.y(log2Up(GlyphInfo.glyphHeight) - 1, 0)

  // 可见区内且当前点阵位为 1 时输出白色
  // glyph_x 取 x 的低 3 位，即字形内的列号；与 FontROM 打包时 bit j 对应第 j 列一致，
  // 故可直接用它索引 glyph_pixel_byte，无需左右翻转。
  val glyph_x = io.x(log2Up(GlyphInfo.glyphWidth) - 1, 0)
  io.rgb := Mux(io.video_on && font_rom.io.glyph_pixel_byte(glyph_x), 0xFFFFFF.U, 0.U)
}
