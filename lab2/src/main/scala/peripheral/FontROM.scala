package peripheral

import chisel3.experimental.{ChiselAnnotation, annotate}
import chisel3.util.experimental.loadMemoryFromFileInline
import chisel3.{Bundle, Input, Module, Output, SyncReadMem, UInt, _}
import firrtl.annotations.MemorySynthInit

import java.io.FileWriter
import java.nio.file.Paths
import javax.imageio.ImageIO

// 字形 ROM：存 8x16 点阵字模。输入字形下标与行号 glyph_y，
// 输出该行 8 个像素（每 bit 一个像素），供 CharacterDisplay 取点。
// 邻居：唯一调用方是 CharacterDisplay。glyph_index 为字形序号（7 位，最多 128 个字形），
// glyph_y 为字形内行号（0..15），输出该行 8 个像素位（bit j 对应第 j 列）。
// mem 是 SyncReadMem 同步读：地址本拍给出、数据下一拍有效，扫描流水需预留这一拍。
// ROM 内容在构建期由位图生成（readFontBitmap），运行时只读、不可写。
class FontROM(fontBitmapFilename: String = "vga_font_8x16.bmp") extends Module {
  val glyphWidth = GlyphInfo.glyphWidth
  val glyphHeight = GlyphInfo.glyphHeight

  val io = IO(new Bundle {
    val glyph_index = Input(UInt(7.W))
    val glyph_y = Input(UInt(4.W))

    val glyph_pixel_byte = Output(UInt(8.W))
  })

  // MemorySynthInit 告诉综合工具该存储器带初始化内容（下面的 hex 文件），
  // 否则 ROM 上电内容未定义，屏幕只会显示乱码。
  annotate(new ChiselAnnotation {
    override def toFirrtl =
      MemorySynthInit
  })

  // elaboration 期先把位图转成 hex 初始化文件，并拿到总行数作为 ROM 深度：
  // 深度 = 字形数 x 每字形 16 行，每行存 1 字节点阵（变量名 glyphCount 实为总行数）。
  // 路径里的反斜杠替换为斜杠，是为兼容 Windows 下生成的路径。
  val (hexTxtPath, glyphCount) = readFontBitmap()
  val mem = SyncReadMem(glyphCount, UInt(8.W))
  loadMemoryFromFileInline(mem, hexTxtPath.toString.replaceAll("\\\\", "/"))
  io.glyph_pixel_byte := mem.read(io.glyph_index * GlyphInfo.glyphHeight.U + io.glyph_y, true.B) // 每字形占 16 行，地址 = 下标*16+行号；同步读，延迟一拍

  // 以下为 elaboration 期 Scala 代码：读 BMP 字模图，生成 ROM 初始化文件
  // 以下为构建期 Scala 代码（在生成 Verilog 的 JVM 里跑），不综合成硬件：
  // 读 classpath 里的字体位图、切分字形、写出 hex 初始化文件，返回路径与总行数。
  def readFontBitmap() = {
    val inputStream = getClass.getClassLoader.getResourceAsStream(fontBitmapFilename)
    val image = ImageIO.read(inputStream)

    // 位图按 8x16 网格切分：横向 glyphColumns 个、纵向 glyphRows 个字形，
    // 字形序号按行优先（row*glyphColumns+col）编号，与运行时 glyph_index 对应。
    val glyphColumns = image.getWidth() / glyphWidth
    val glyphRows = image.getHeight / glyphHeight
    val glyphCount = glyphColumns * glyphRows
    val glyphs = new Array[UInt](glyphCount * GlyphInfo.glyphHeight)

    // 三层循环逐字形、逐行、逐像素扫描：非白像素记为亮点 1，
    // 第 j 列写入 lineInt 的 bit j，与运行时按 glyph_x 取位的方向一致。
    // 每行点阵存入 glyphs 数组，位置 = 字形序号*16+行号，与读地址公式对应。
    for (row <- 0 until glyphRows) {
      for (col <- 0 until glyphColumns) {
        for (i <- 0 until glyphHeight) {
          var lineInt = 0
          for (j <- 0 until glyphWidth) {
            if (image.getRGB(col * glyphWidth + j, row * glyphHeight + i) != 0xFFFFFFFF) { // 非白像素记为 1，bit j 对应横向第 j 列
              lineInt |= (1 << j)
            }
          }
          glyphs((row * glyphColumns + col) * GlyphInfo.glyphHeight + i) = lineInt.U(8.W)
        }
      }
    }
    // 把点阵写到 verilog/ 目录的 hex 文件：每行先写 @地址（十六进制）再写 2 位十六进制字节，
    // 这是 loadMemoryFromFileInline 认的初始化格式。
    val currentDir = System.getProperty("user.dir")
    val hexTxtPath = Paths.get(currentDir, "verilog", f"${fontBitmapFilename}.txt")
    val writer = new FileWriter(hexTxtPath.toString)
    for (i <- glyphs.indices) {
      writer.write(f"@$i%x\n${glyphs(i).litValue}%02x\n") // 写成 @地址 + 十六进制字节，供 loadMemoryFromFileInline 加载
    }
    writer.close()
    (hexTxtPath, glyphs.length)
  }
}
