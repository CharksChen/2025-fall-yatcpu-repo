// Copyright 2021 Howard Lau
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
指令 ROM：elaboration（生成电路）时把.asmbin 程序文件读进来，固化成一块只读
存储器；运行时 ROMLoader 按字索引逐个读出，再搬进 RAM 的入口地址 0x1000，CPU 之后从
RAM 取指。所以这块 ROM 只在上电加载阶段用一次，不是 CPU 直接取指的地方。
关键点：
- 地址是“字索引”不是字节地址：第 0 个字、第 1 个字……，所以这里不右移 2 位
（对比 Memory 的字节地址要右移 2）；地址对齐由 ROMLoader 写 RAM 时左移 2 保证。
- 用 Mem（异步读）不用 SyncReadMem：地址给出当拍数据就出来，ROMLoader 每拍搬一个字
不需要等读延迟；容量小（一个程序几百到几千字），异步读综合代价可接受。
- capacity 是公开的 val，外部（Top/测试顶层）读它来构造 ROMLoader，决定搬运字数；
它包含程序末尾人为追加的 3 条 NOP。
- readAsmBinary 是纯 Scala 软件代码，只在 elaboration 期在 JVM 里跑，不生成硬件；
它把二进制转成 verilog 目录下的.txt 初始化文件，再用 loadMemoryFromFileInline
把内容嵌进生成的 Verilog/仿真模型。
连接关系：io.address ← ROMLoader.rom_address；io.data → ROMLoader.rom_data。
可能的验收问题：
Q1：为什么 ROM 地址不右移 2？ A：它按字编址，地址本身就是第几个字；
字节地址换算发生在 ROMLoader 写 RAM 时（左移 2 加基址 0x1000）。
Q2：末尾为什么加 3 条 NOP（0x00000013）？ A：程序跑飞或返回地址落在末尾时有缓冲，
addi x0,x0,0 是不做事的空指令，避免读到未初始化内容；也让容量留一点余量。
Q3：程序文件怎么找到？ A：先按文件系统路径找，找不到再按 classpath 资源找
（src/main/resources 下的.asmbin 打包进 jar 后走后者）。
Q4：字节序怎么处理？ A：文件里每条指令 4 字节小端存放，ByteBuffer 设 LITTLE_ENDIAN
读成 Int，再与 0xFFFFFFFF 相与转成无符号 BigInt。
*/
package peripheral // 包名：外设包

import chisel3._ // Chisel 本体：Module/Mem/IO 等
import chisel3.experimental.{ChiselAnnotation, annotate} // 给电路节点挂标注（annotation）的实验 API
import chisel3.util.experimental.loadMemoryFromFileInline // 把初始化文件内容内嵌进存储器的工具函数
import firrtl.annotations.MemorySynthInit // FIRRTL 标注：告诉后端这块存储器要带初始值综合
import riscv.Parameters // 全局参数：AddrWidth=32.W、InstructionWidth=32.W

import java.io.FileWriter // Java 文件写入器：写.txt 初始化文件（elaboration 期软件代码）
import java.nio.file.{Files, Paths} // Java 文件系统 API：判断文件存在、拼路径、开输入流
import java.nio.{ByteBuffer, ByteOrder} // Java 字节缓冲：按小端序把 4 字节拼成一个 Int

class InstructionROM(instructionFilename: String) extends Module { // 指令 ROM 模块；参数是程序文件名（elaboration 期字符串，如 "fibonacci.asmbin"）
val io = IO(new Bundle { // 端口定义：只有读口，没有写口（只读）
val address = Input(UInt(Parameters.AddrWidth)) // 输入：字索引地址，32 位（实际只用低若干位，由 ROMLoader 从 0 递增给出）
val data = Output(UInt(Parameters.InstructionWidth)) // 输出：该索引处的 32 位指令字，异步读当拍有效
}) // IO 定义结束

val (instructionsInitFile, capacity) = readAsmBinary(instructionFilename) // elaboration 期调用下面的 Scala 函数：返回 (初始化文件路径, 总字数)；capacity 是公开 val，外部据此构造 ROMLoader
val mem = Mem(capacity, UInt(Parameters.InstructionWidth)) // ★存储阵列：capacity 个 32 位字；Mem 是异步读（组合读），地址变数据立刻变，区别于 Memory 的 SyncReadMem 同步读
annotate(new ChiselAnnotation { // 给当前模块挂一个标注，传给 FIRRTL 后端
override def toFirrtl = // 标注转换为 FIRRTL 标注的方法（多行表达式，下一行是返回值）
MemorySynthInit // 表示这块存储器在综合时要带初始内容（上电即有程序），而不是空 RAM
}) // annotate 调用结束
loadMemoryFromFileInline(mem, instructionsInitFile.toString.replaceAll("\\\\", "/")) // 把.txt 初始化文件内容内嵌为 mem 的初值；replaceAll 把 Windows 路径反斜杠换成斜杠，避免后端解析路径出错
io.data:= mem.read(io.address) // 异步读：data 组合地等于 mem[address]，ROMLoader 每拍给新索引就能当拍拿到指令字并写入 RAM

def readAsmBinary(filename: String) = { // elaboration 期 Scala 函数：读.asmbin、生成.txt 初始化文件，返回 (文件路径, 字数)；不生成任何硬件
val inputStream = if (Files.exists(Paths.get(filename))) { // 先看当前工作目录下有没有这个文件（Scala if 是表达式，整段赋值给 inputStream）
Files.newInputStream(Paths.get(filename)) // 有就直接按路径打开文件输入流
} else { // 文件系统里没有时走这一支
getClass.getClassLoader.getResourceAsStream(filename) // 按 classpath 资源打开（src/main/resources 里的.asmbin 编译后在 classpath 上）；若也不存在会返回 null，后面会空指针报错
} // inputStream 确定完毕
var instructions = new Array[BigInt](0) // 指令字数组，初始为空；用 BigInt 存无符号 32 位值，避免 Int 符号问题；var 表示可重新赋值
val arr = new Array[Byte](4) // 4 字节缓冲：每次读一条 32 位指令的原始字节
while (inputStream.read(arr) == 4) { // 循环读文件：每次读满 4 字节才处理；不足 4 字节的尾巴（正常程序不该有）会被丢弃，读到文件尾 read 返回 -1 退出
val instBuf = ByteBuffer.wrap(arr) // 把 4 字节包成 ByteBuffer 以便按序拼整数
instBuf.order(ByteOrder.LITTLE_ENDIAN) // 设小端序：文件中先出现的字节是最低字节（RISC-V 工具链输出小端）
val inst = BigInt(instBuf.getInt() & 0xFFFFFFFFL) // 按小端读成 Int，再与 0xFFFFFFFF 相与去掉符号扩展，得到 0..2^32-1 的无符号值
instructions = instructions:+ inst // 把这条指令追加到数组末尾（:+ 是 Scala 追加运算符；每次复制数组，程序不大所以可接受）
} // 文件读完，instructions 里是全部指令字
instructions = instructions:+ BigInt(0x00000013L) // 末尾追加第 1 条 NOP：0x00000013 = addi x0,x0,0，什么都不做
instructions = instructions:+ BigInt(0x00000013L) // 末尾追加第 2 条 NOP：给程序末尾留缓冲，跑过头也先执行空指令
instructions = instructions:+ BigInt(0x00000013L) // 末尾追加第 3 条 NOP：这 3 条也计入 capacity，ROMLoader 会一并搬进 RAM
val currentDir = System.getProperty("user.dir") // 取当前工作目录（运行 sbt 的目录，通常是 lab1/ 或 lab2/）
val exeTxtPath = Paths.get(currentDir, "verilog", f"${instructionFilename}.txt") // 初始化文件路径：verilog/<程序名>.txt，如 verilog/fibonacci.asmbin.txt；f 是 Scala 格式化插值字符串
val writer = new FileWriter(exeTxtPath.toString) // 打开文件写入器（要求 verilog 目录已存在，否则抛异常）
for (i <- instructions.indices) { // 遍历每个指令字的下标 i（0 到 capacity-1）
writer.write(f"@$i%x\n${instructions(i)}%08x\n") // 写一行地址标记 @<十六进制地址> 再写一行 8 位十六进制指令字，这是 loadMemoryFromFileInline 认的初始化格式
} // 全部指令写完
writer.close() // 关闭写入器，刷盘
(exeTxtPath, instructions.length) // 返回二元组：(初始化文件路径, 总字数含 3 条 NOP)；后者即 capacity
} // readAsmBinary 结束
} // InstructionROM 结束
