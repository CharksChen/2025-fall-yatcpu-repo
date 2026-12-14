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

package peripheral

import chisel3._
import chisel3.experimental.{ChiselAnnotation, annotate}
import chisel3.util.experimental.loadMemoryFromFileInline
import firrtl.annotations.MemorySynthInit
import riscv.Parameters

import java.io.FileWriter
import java.nio.file.{Files, Paths}
import java.nio.{ByteBuffer, ByteOrder}

// 指令 ROM：构建期把程序二进制（小端、每 4 字节一条指令）转成 hex 初始化 Mem；
// 上电后 ROMLoader 按字地址逐条读出、拷进 Memory，CPU 再从 Memory 取指。
// 角色：保存程序镜像的只读存储，上电由 ROMLoader 逐字搬进 Memory 后 CPU 才取指，
// 故本模块不接 CPU 总线，只有一个字地址输入和指令输出。
// mem 用普通 Mem（组合读）：地址给出当拍即出数据，Loader 每拍可搬一字；
// 内容在构建期由二进制文件生成 hex 初始化（readAsmBinary），运行时不可写。
class InstructionROM(instructionFilename: String) extends Module {
  val io = IO(new Bundle {
    val address = Input(UInt(Parameters.AddrWidth))
    val data = Output(UInt(Parameters.InstructionWidth))
  })

  // elaboration 期先读程序二进制、生成 hex 初始化文件，capacity 为指令条数（含末尾 NOP），
  // 决定 ROM 深度，也由顶层传给 ROMLoader 作为搬运字数。
  // MemorySynthInit 标注使综合工具把 hex 内容烧进 ROM 初值。
  val (instructionsInitFile, capacity) = readAsmBinary(instructionFilename)
  val mem = Mem(capacity, UInt(Parameters.InstructionWidth))
  annotate(new ChiselAnnotation {
    override def toFirrtl =
      MemorySynthInit
  })
  loadMemoryFromFileInline(mem, instructionsInitFile.toString.replaceAll("\\\\", "/"))
  io.data := mem.read(io.address) // 地址是字序号而非字节地址（Loader 写内存时左移 2 位）

  // 以下为构建期 Scala 代码，不是硬件：读二进制、补 NOP、写出 hex 初始化文件
  // 以下为构建期 Scala 代码（生成 Verilog 时在 JVM 里跑），不综合成硬件：
  // 读 .bin 程序文件、按小端拼指令、补 NOP、写 hex 初始化文件。
  def readAsmBinary(filename: String) = {
    // 文件查找：先按文件系统路径找，找不到再从 classpath 资源里读，
    // 这样测试（资源目录）和上板（指定路径）两种用法都能工作。
    val inputStream = if (Files.exists(Paths.get(filename))) {
      Files.newInputStream(Paths.get(filename))
    } else {
      getClass.getClassLoader.getResourceAsStream(filename)
    }
    var instructions = new Array[BigInt](0)
    val arr = new Array[Byte](4)
    // 每读满 4 字节拼一条 32 位指令：ByteBuffer 按小端解释，与 RISC-V 指令存储序一致，
    // & 0xFFFFFFFFL 把有符号 Int 转成无符号值存入 BigInt，避免符号扩展污染高位。
    // 不足 4 字节的尾部残片会被丢弃，程序文件应为 4 的整数倍长。
    while (inputStream.read(arr) == 4) {
      val instBuf = ByteBuffer.wrap(arr)
      instBuf.order(ByteOrder.LITTLE_ENDIAN)
      val inst = BigInt(instBuf.getInt() & 0xFFFFFFFFL)
      instructions = instructions :+ inst
    }
    instructions = instructions :+ BigInt(0x00000013L) // 末尾补 3 条 NOP（addi x0, x0, 0）防程序跑飞
    instructions = instructions :+ BigInt(0x00000013L)
    instructions = instructions :+ BigInt(0x00000013L)
    // 写 hex 初始化文件到 verilog/ 目录：@地址（十六进制字序号）+ 8 位十六进制指令，
    // 供 loadMemoryFromFileInline 在综合/仿真时载入 ROM。
    val currentDir = System.getProperty("user.dir")
    val exeTxtPath = Paths.get(currentDir, "verilog", f"${instructionFilename}.txt")
    val writer = new FileWriter(exeTxtPath.toString)
    for (i <- instructions.indices) {
      writer.write(f"@$i%x\n${instructions(i)}%08x\n")
    }
    writer.close()
    (exeTxtPath, instructions.length)
  }
}
