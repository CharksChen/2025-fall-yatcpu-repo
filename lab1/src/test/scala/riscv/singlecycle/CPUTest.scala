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

// 整机测试：CPU+内存+指令 ROM+加载器跑三个真实程序，再经调试端口读内存/寄存器比对。
// fibonacci 递归算 fib(10)=55；quicksort 排成 0~9；sb 验字节存取与扩展。
// 策略：黑盒整机验证——不逐条 poke 指令，而是让 CPU 真跑汇编程序，最后查内存/寄存器终态。
// 因此它同时覆盖取指、译码、执行、访存、写回的配合；失败时定位不如单元测试精确。
// 【验收重点】调试端口是旁路观察口，不参与程序执行；读到的值是程序跑完后留下的结果。

package riscv.singlecycle


import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import peripheral.{InstructionROM, Memory, ROMLoader}
import riscv.core.{CPU, ProgramCounter}
import riscv.{Parameters, TestAnnotations}

import java.nio.{ByteBuffer, ByteOrder}


// 测试顶层：连成可跑程序的最小系统，exeFilename 为要加载的 .asmbin，调试端口供外部读内存/寄存器
// exeFilename 决定 InstructionROM 装哪支 .asmbin，三个用例共用同一顶层、只换程序。
// mem_debug_* 读内存字，regs_debug_* 读通用寄存器；地址宽度由 Parameters 统一定义。
class TestTopModule(exeFilename: String) extends Module {
  val io = IO(new Bundle {
    val mem_debug_read_address = Input(UInt(Parameters.AddrWidth))
    val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
    val mem_debug_read_data = Output(UInt(Parameters.DataWidth))
  // 调试读地址是输入、读数据是输出；测试 poke 地址后 expect 数据。
  // 内存调试读需等一拍（同步读），寄存器调试读异步，两个用例的写法差异正源于此。
  })

  // 8KB 内存；ROM 装程序，加载器在仿真开始时把程序搬入内存
  val mem = Module(new Memory(8192))
  val instruction_rom = Module(new InstructionROM(exeFilename))
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity))
  // Memory(8192) 是 8KB 主存，程序和数据都在里面；ROM 只存待加载的程序镜像。
  // ROMLoader 把镜像搬到 EntryAddress，搬运期间 CPU 不能取指（见下方 instruction_valid）。
  // capacity 传给加载器，是为了知道要搬多少字/何时搬完。

  rom_loader.io.rom_data := instruction_rom.io.data
  rom_loader.io.load_address := Parameters.EntryAddress
  instruction_rom.io.address := rom_loader.io.rom_address
  // 三根线构成搬运回路：加载器给 ROM 地址，ROM 回数据，load_address 定写入内存的起点；
  // EntryAddress 是 CPU 复位后开始执行的地址，程序必须落在那里才能被取到。

  // CPU 4 分频：计数为 0 时才给一拍（给加载/访存留时序余量）
  // 【验收重点】为何 4 分频：内存/加载逻辑跑默认时钟，CPU 每 4 拍才走一拍，
  // 给同步内存读出指令/数据留出稳定时间；单周期指一个 CPU 拍完成一条指令，不是流水线。
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U)
  val CPU_tick = Wire(Bool())
  val CPU_next = Wire(UInt(2.W))
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)
  CPU_tick := CPU_clkdiv === 0.U
  CPU_clkdiv := CPU_next

  // withClock 内 CPU 用分频时钟，其余模块用默认时钟
  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    cpu.io.debug_read_address := 0.U
    // 程序搬完才置 instruction_valid，CPU 开始取指执行
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction


    // 搬运中加载器占内存总线、CPU 读数据给 0；搬完后反之
    // 内存只有一个 bundle 接口，搬运和执行不能同时用：用 load_finished 做总线仲裁。
    // 未搬完：加载器 <> 内存（双向整束连接），CPU 读数据强制 0，防止它误用半成品程序。
    // 搬完：CPU <> 内存正常访存，加载器读数据给 0 避免悬空/多驱动。
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      cpu.io.memory_bundle <> mem.io.bundle
    }

    // 寄存器调试读直接透传到 CPU 内部寄存器堆的调试口。
    // 这里第二次给 debug_read_address 赋值覆盖了上面的 0.U，Chisel 中后赋值优先，实际接的是外部地址。
    cpu.io.debug_read_address := io.regs_debug_read_address
    io.regs_debug_read_data := cpu.io.debug_read_data
  }

  mem.io.debug_read_address := io.mem_debug_read_address
  io.mem_debug_read_data := mem.io.debug_read_data
}


// 程序 1：递归算 fib(10)，结果 55 存在内存地址 4
// 刺激：加载 fibonacci.asmbin 后自由运行约 5 万个默认时钟拍（约 1.25 万 CPU 拍）。
// 期望：内存地址 4 的字等于 55，即 fib(10)；递归调用会反复用栈和 jal/jalr/分支。
// 证明：算术、分支、跳转链接、栈访存等指令在整机里配合正确，而非单模块孤立正确。
// 限制：只查最终结果，不查调用深度、中间 fib 值，也不查寄存器终态；死循环靠超时暴露。
class FibonacciTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "calculate recursively fibonacci(10)" in {
    test(new TestTopModule("fibonacci.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // 跑 50x1000 拍（4 分频约 12500 CPU 拍），足够跑完递归
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // 防超时
      }

      // 地址 4 是程序约定存放结果的位置（不是 fib 的参数）；先 poke 地址、step 一拍等同步读出。
      // 循环里每 1000 拍 poke 一次调试地址是“防超时”心跳，地址值本身与程序执行无关。
      c.io.mem_debug_read_address.poke(4.U)
      c.clock.step()
      c.io.mem_debug_read_data.expect(55.U)
    }
  }
}

// 程序 2：10 个数快速排序，内存地址 4、8、...、40 应依次为 0~9
// 刺激：加载 quicksort.asmbin 自由运行同样约 5 万拍，排序在内存数组上原地进行。
// 期望：地址 4,8,...,40 十个字依次为 0..9；地址步进 4 是因为每元素占一个 32 位字。
// 证明：比较/分支、数组寻址（基址+偏移）、load/store 交换在真实程序中协同工作。
// 限制：只验升序终态，不验排序过程、稳定性，也不覆盖更大/含负数数组。
class QuicksortTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "quicksort 10 numbers" in {
    test(new TestTopModule("quicksort.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // 防超时
      }
      // 逐个读回排序结果比对
      // i 从 1 到 10：地址 4*i，期望值 i-1，即第 1 个元素应为 0、第 10 个应为 9。
      // 每读一个字都要 step 一拍等内存同步读数据稳定，再 expect；不能连 poke 十个地址一起查。
      for (i <- 1 to 10) {
        c.io.mem_debug_read_address.poke((4 * i).U)
        c.clock.step()
        c.io.mem_debug_read_data.expect((i - 1).U)
      }
    }
  }
}

// 程序 3：sb/lb/lbu 字节存取，验字节选通与符号/零扩展
// 刺激：加载 sb.asmbin 运行 500 拍（程序短，无需 5 万拍）；随后读 x5/x6/x1 三个寄存器。
// 期望：x5=0xDEADBEEF（完整字），x6=0xEF（取出的低字节），x1=0x15EF（拼接结果）。
// 证明：sb 只写目标字节不破坏邻字节，字节选通（write_strobe）与扩展路径正确。
// 【验收重点】0xEF 最高位为 1：若是 lb 符号扩展应得 0xFFFFFFEF，得 0xEF 说明此处走零扩展。
class ByteAccessTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU"
  it should "store and load single byte" in {
    test(new TestTopModule("sb.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 500) {
        c.clock.step()
        c.io.mem_debug_read_address.poke((i * 4).U) // 防超时
      }
      // 寄存器调试读是异步的：poke 地址后立刻 expect，不用 step，这与内存读形成对比。
      // 限制：只查三个寄存器终态，不直接查内存中每个字节，也不覆盖 sh/lh 半字路径。
      c.io.regs_debug_read_address.poke(5.U)
      c.io.regs_debug_read_data.expect(0xDEADBEEFL.U) // x5：程序写入的完整字
      c.io.regs_debug_read_address.poke(6.U)
      c.io.regs_debug_read_data.expect(0xEF.U) // x6：取出的一个字节
      c.io.regs_debug_read_address.poke(1.U)
      c.io.regs_debug_read_data.expect(0x15EF.U) // x1：字节操作拼接后的结果
      // 寄存器堆异步读：poke 地址后不用等时钟沿即可 expect
    }
  }
}
