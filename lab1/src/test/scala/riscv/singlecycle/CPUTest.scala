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

// ============================================================================
// 测试对象：整个单周期 CPU（整机测试，不再是单个模块）
// 测试内容：把 CPU、内存、指令 ROM、ROM 加载器连起来，跑三个真实程序，
//           最后从内存 / 寄存器里读结果并比对，验证整条数据通路和全部
//           控制信号配合起来是对的。
//   程序 1：fibonacci.asmbin——递归算 fib(10)，期望结果 55
//   程序 2：quicksort.asmbin——给 10 个数快排，期望排成 0～9
//   程序 3：sb.asmbin——字节读写，验证 sb / lb / lbu 的字节操作与扩展
// 测试方法：测试顶层模块 TestTopModule 提供调试读端口（mem_debug_read_address、
//           regs_debug_read_address），poke 要检查的地址、expect 读回的数据。
// ============================================================================

package riscv.singlecycle


import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import peripheral.{InstructionROM, Memory, ROMLoader}
import riscv.core.{CPU, ProgramCounter}
import riscv.{Parameters, TestAnnotations}

import java.nio.{ByteBuffer, ByteOrder}


// 测试顶层模块：把 CPU 与内存、外设连成一个能跑程序的最小系统。
// exeFilename 是要加载的程序文件名（如 "fibonacci.asmbin"）。
class TestTopModule(exeFilename: String) extends Module {
  val io = IO(new Bundle {
    // 调试端口：从外部指定要读的内存地址 / 寄存器编号，并读出数据
    val mem_debug_read_address = Input(UInt(Parameters.AddrWidth))
    val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
    val mem_debug_read_data = Output(UInt(Parameters.DataWidth))
  })

  // 8192 字节内存；指令 ROM（按文件名装载 .asmbin 程序）；
  // ROM 加载器负责在仿真开始时把程序从 ROM 搬进内存
  val mem = Module(new Memory(8192))
  val instruction_rom = Module(new InstructionROM(exeFilename))
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity))

  // ROM 加载器的接线：读 ROM 数据、从入口地址开始搬、向 ROM 提供读地址
  rom_loader.io.rom_data := instruction_rom.io.data
  rom_loader.io.load_address := Parameters.EntryAddress
  instruction_rom.io.address := rom_loader.io.rom_address

  // CPU 时钟 4 分频：2 位计数器 0→1→2→3 循环，只有计到 0 时才给 CPU 一个时钟沿，
  // 即 CPU 每 4 个测试时钟才走一拍（给 ROM 加载和内存访问留时序余量）
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U)
  val CPU_tick = Wire(Bool())
  val CPU_next = Wire(UInt(2.W))
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)
  CPU_tick := CPU_clkdiv === 0.U
  CPU_clkdiv := CPU_next

  // withClock：花括号内的 CPU 使用分频后的时钟，其余模块（内存、ROM 加载器）
  // 仍使用默认时钟
  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    cpu.io.debug_read_address := 0.U
    // 程序搬完（load_finished 为真）才拉高 instruction_valid，CPU 开始取指执行
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction


    // 程序还在搬运时：ROM 加载器接内存总线，CPU 的内存读数据强制给 0；
    // 搬运完成后：CPU 接内存总线，ROM 加载器的读数据给 0
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      cpu.io.memory_bundle <> mem.io.bundle
    }

    // CPU 的寄存器调试读端口直通到顶层模块的调试端口
    cpu.io.debug_read_address := io.regs_debug_read_address
    io.regs_debug_read_data := cpu.io.debug_read_data
  }

  // 内存的调试读端口直通到顶层模块的调试端口
  mem.io.debug_read_address := io.mem_debug_read_address
  io.mem_debug_read_data := mem.io.debug_read_data
}


// 程序 1：递归计算 fibonacci(10)，期望结果 55 存在内存地址 4 处
class FibonacciTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "calculate recursively fibonacci(10)" in {
    test(new TestTopModule("fibonacci.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // 让 CPU 跑 50 × 1000 个测试时钟（CPU 是 4 分频，相当于约 12500 拍），
      // 足够跑完递归程序；循环里顺带 poke 调试地址，避免长时间无交互导致测试超时
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }

      // 读内存地址 4，期望 fib(10) = 55
      c.io.mem_debug_read_address.poke(4.U)
      c.clock.step()
      c.io.mem_debug_read_data.expect(55.U)
    }
  }
}

// 程序 2：对 10 个数做快速排序，期望内存地址 4、8、…、40 处依次是 0～9
class QuicksortTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "quicksort 10 numbers" in {
    test(new TestTopModule("quicksort.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // 先让 CPU 跑足够长的时间完成排序（同上，循环里 poke 调试地址防超时）
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      // 逐个读内存地址 4、8、…、40，期望排好序的结果依次为 0、1、…、9
      for (i <- 1 to 10) {
        c.io.mem_debug_read_address.poke((4 * i).U)
        c.clock.step()
        c.io.mem_debug_read_data.expect((i - 1).U)
      }
    }
  }
}

// 程序 3：字节读写测试，验证 sb（存字节）、lb / lbu（读字节）的正确性，
// 包括字节选通（write_strobe）和符号扩展 / 零扩展
class ByteAccessTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "store and load single byte" in {
    test(new TestTopModule("sb.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // 让 CPU 跑 500 个测试时钟完成程序（循环里 poke 调试地址防超时）
      for (i <- 1 to 500) {
        c.clock.step()
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      // 读 x5，期望 0xDEADBEEF（程序写入的完整字）
      c.io.regs_debug_read_address.poke(5.U)
      c.io.regs_debug_read_data.expect(0xDEADBEEFL.U)
      // 读 x6，期望 0xEF（用 lb/lbu 从该字里取出的一个字节）
      c.io.regs_debug_read_address.poke(6.U)
      c.io.regs_debug_read_data.expect(0xEF.U)
      // 读 x1，期望 0x15EF（字节操作与拼接后的结果）
      c.io.regs_debug_read_address.poke(1.U)
      c.io.regs_debug_read_data.expect(0x15EF.U)
      // 注意：寄存器堆是异步读，poke 读地址后不用等时钟沿就能直接 expect
    }
  }
}
