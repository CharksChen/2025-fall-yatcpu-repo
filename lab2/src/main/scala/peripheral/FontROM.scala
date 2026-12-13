/*
 * ================= 文件总览：字库 ROM（8x16 点阵字体） =================
 * 角色：存所有字符的字形点阵，供 CharacterDisplay 渲染时查询：
 *       给“第几个字形 + 字形第几行”，回该行 8 个像素的明暗位图。
 *       本文件没有大段手写数据表——字库数据来自一张位图图片
 *       vga_font_8x16.bmp（在 src/main/resources 下，128x128 像素，
 *       按 8x16 切成横 16 个、纵 8 个，共 128 个字形），
 *       在生成 Verilog 的 elaboration 阶段由普通 Scala 代码
 *       （readFontBitmap 函数）读图、打包成字节、写成十六进制
 *       文本文件，再用 loadMemoryFromFileInline 把数据灌进
 *       硬件存储器的初始值。也就是说 readFontBitmap 是“造硬件时”
 *       在电脑上跑的程序，不是硬件电路本身。
 * 存储组织：SyncReadMem 共 2048 项、每项 8 位。
 *       地址 = glyph_index*16 + glyph_y，即每个字形占连续 16 项
 *       （16 行），每项一字节对应一行 8 个像素，bit0 是最左列、
 *       bit7 是最右列，位为 1 表示笔画（亮）、0 表示背景（暗）。
 *       128 个字形 x 16 行 = 2048 项正好填满。
 * 与 CPU 总线的连接：不接总线、没有 MMIO 寄存器，CPU 无法直接
 *       读写字库；唯一接口是给 CharacterDisplay 的查询口。
 *       字符码到 glyph_index 的换算（ASCII-31）在 CharacterDisplay
 *       里做，本模块只认字形编号：0 号空白、1 号空格、34 号是 'A'。
 * 输入输出：glyph_index 7 位（0..127 号字形）、glyph_y 4 位
 *       （0..15 行）为输入；glyph_pixel_byte 8 位为输出。
 *       同步读：地址本周期给出，数据下一周期才出现在输出上
 *       （SyncReadMem 的固有延迟，CharacterDisplay 靠坐标
 *       推进慢于主时钟来容忍这拍延迟）。
 * 可能的验收问题：
 *   Q1 字库数据从哪来？A：elaboration 时读 vga_font_8x16.bmp，
 *      非白色像素记 1、白色记 0，按行打包成字节写入 ROM 初值。
 *   Q2 为什么 bit0 是最左列而不是最右？A：打包循环里第 j 列
 *      放进第 j 位（1 左移 j），j=0 是最左列，所以 bit0 最左；
 *      CharacterDisplay 用 x 低 3 位直接当位下标与之对应。
 *   Q3 地址为什么是 index*16+y？A：每字形 16 行连续存放，
 *      先跳过前面 index 个字形的全部行，再加行号。
 *   Q4 这是 ROM 还是 RAM？A：SyncReadMem 本身可写，但本模块
 *      只接了读口、没有写口，综合后就是只读存储器（ROM）。
 */

package peripheral // 本文件属于 peripheral 包（注意：本文件没有版权头）

import chisel3.experimental.{ChiselAnnotation, annotate} // 给硬件节点附加注解的机制
import chisel3.util.experimental.loadMemoryFromFileInline // 把文件内容作为存储器初始值内嵌进生成的 Verilog
import chisel3.{Bundle, Input, Module, Output, SyncReadMem, UInt, _} // Chisel 基础类型与同步读存储器
import firrtl.annotations.MemorySynthInit // 注解类型：要求综合时保留存储器初始值

import java.io.FileWriter // 以下三个是普通 Java/Scala 库，只在 elaboration 时用
import java.nio.file.Paths // 拼文件路径
import javax.imageio.ImageIO // 读 BMP 图片

// FontROM：字库只读存储器。参数 fontBitmapFilename 是字库位图
// 的资源文件名，默认 vga_font_8x16.bmp，实例化处不传参用默认值。
class FontROM(fontBitmapFilename: String = "vga_font_8x16.bmp") extends Module {
  val glyphWidth = GlyphInfo.glyphWidth // 字形宽 8 像素（取自 CharacterDisplay.scala 的 GlyphInfo）
  val glyphHeight = GlyphInfo.glyphHeight // 字形高 16 像素

  val io = IO(new Bundle {
    val glyph_index = Input(UInt(7.W)) // 字形编号 0..127，7 位
    val glyph_y = Input(UInt(4.W)) // 字形行号 0..15，4 位

    val glyph_pixel_byte = Output(UInt(8.W)) // 该行 8 位点阵，bit0 最左列，1=笔画
  })

  // 给本模块附加 MemorySynthInit 注解：告诉后端流程，这个存储器
  // 的初始值在综合（上板）时也要保留，不能只在仿真时有效。
  // annotate 接收一个 ChiselAnnotation，toFirrtl 返回 FIRRTL 注解。
  annotate(new ChiselAnnotation {
    override def toFirrtl =
      MemorySynthInit
  })

  // elaboration 时调用 readFontBitmap 读图打包：
  // 返回 (十六进制文本文件路径, 存储器总项数)。
  // 注意变量名 glyphCount 有误导性：它实际是“总行数”
  // = 字形数 x 每字形行数 = 128x16 = 2048，不是字形个数。
  val (hexTxtPath, glyphCount) = readFontBitmap()
  // 硬件存储器本体：glyphCount(2048) 项、每项 8 位的同步读存储器。
  val mem = SyncReadMem(glyphCount, UInt(8.W))
  // 把文本文件里的十六进制数据设为存储器初始值并内嵌进 Verilog。
  // replaceAll 把 Windows 路径的反斜杠换成正斜杠，避免转义问题
  // （Scala 字符串里写四个反斜杠表示匹配一个反斜杠字符）。
  loadMemoryFromFileInline(mem, hexTxtPath.toString.replaceAll("\\\\", "/"))
  // 读口：地址 = 字形编号*16 + 行号（每字形占 16 项），
  // 第二个参数 true.B 是读使能，恒开，即每周期都读。
  // 同步读语义：本周期地址在时钟沿被采样，数据下一周期输出。
  // 乘法是乘常数 16，综合后等价于左移 4 位拼接行号。
  io.glyph_pixel_byte := mem.read(io.glyph_index * GlyphInfo.glyphHeight.U + io.glyph_y, true.B)

  // readFontBitmap：elaboration 阶段的普通 Scala 函数（不是硬件）。
  // 读 BMP 字库图 -> 按字形切分 -> 每行打包成一字节 ->
  // 写成 $readmemh 风格的十六进制文本（@地址 换行 数据），
  // 返回 (文件路径, 总项数)。图片为 128x128、8x16 一字形，
  // 故横 16 个字形、纵 8 排，共 128 个字形、2048 行数据。
  def readFontBitmap() = {
    // 从 classpath 资源里打开位图（src/main/resources 下的文件）
    val inputStream = getClass.getClassLoader.getResourceAsStream(fontBitmapFilename)
    val image = ImageIO.read(inputStream) // 解码 BMP 得到图片对象

    val glyphColumns = image.getWidth() / glyphWidth // 横向字形数 = 128/8 = 16
    val glyphRows = image.getHeight / glyphHeight // 纵向字形排数 = 128/16 = 8
    val glyphCount = glyphColumns * glyphRows // 字形总数 = 16x8 = 128（此处的 glyphCount 才是字形数）
    // 存放全部点阵行的数组：每字形 16 行，共 128x16 = 2048 个字节项。
    // 元素类型是 Chisel 的 UInt 字面量，后面取 litValue 写文件。
    val glyphs = new Array[UInt](glyphCount * GlyphInfo.glyphHeight)

    for (row <- 0 until glyphRows) { // 遍历字形的每一排（纵向 8 排）
      for (col <- 0 until glyphColumns) { // 遍历该排的每个字形（横向 16 个）
        for (i <- 0 until glyphHeight) { // 遍历字形的每一行点阵（16 行）
          var lineInt = 0 // 本行点阵的累积值，先清零
          for (j <- 0 until glyphWidth) { // 遍历本行的每一列像素（8 列，j=0 最左）
            // 取像素颜色：字形在图中的像素坐标 =
            // (col*8+j, row*16+i)。颜色不是纯白 0xFFFFFFFF
            // 就当作笔画（图中笔画为黑、背景为白）。
            if (image.getRGB(col * glyphWidth + j, row * glyphHeight + i) != 0xFFFFFFFF) {
              lineInt |= (1 << j) // 第 j 列是笔画就把第 j 位置 1（故 bit0 对应最左列）
            }
          }
          // 存入数组：下标 = 字形序号*16 + 行号，
          // 字形序号按行优先 = row*16+col，与硬件读地址公式一致。
          glyphs((row * glyphColumns + col) * GlyphInfo.glyphHeight + i) = lineInt.U(8.W)
        }
      }
    }
    val currentDir = System.getProperty("user.dir") // 当前工作目录（运行 sbt 的目录）
    // 输出文本路径：工作目录/verilog/vga_font_8x16.bmp.txt
    // （verilog 目录需事先存在，否则 FileWriter 会抛异常。）
    val hexTxtPath = Paths.get(currentDir, "verilog", f"${fontBitmapFilename}.txt")
    val writer = new FileWriter(hexTxtPath.toString) // 打开文本文件准备写入
    for (i <- glyphs.indices) { // 遍历全部 2048 项
      // 每项写两行：@十六进制地址、两位十六进制数据，
      // 这是 Verilog $readmemh 的标准格式。f 插值里
      // @ 后跟 %x 是地址、%02x 是补零到两位的字节值，
      // litValue 取 UInt 字面量的整数值。
      writer.write(f"@$i%x\n${glyphs(i).litValue}%02x\n")
    }
    writer.close() // 关闭文件，确保数据落盘
    (hexTxtPath, glyphs.length) // 返回路径与总项数 2048（元组解构给上面的 val）
  }
}
