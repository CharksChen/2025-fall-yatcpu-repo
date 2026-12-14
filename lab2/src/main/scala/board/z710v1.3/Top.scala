// Copyright 2022 Canbin Huang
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

package board.z710v1_3

import chisel3._
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}
import chisel3.util.Cat
import peripheral._
import riscv.Parameters
import riscv.core.{CPU, ProgramCounter}

// Zybo Z7-10（z710 v1.3）顶层：CPU + 内存 + UART，默认程序 say_goodbye.asmbin，
// 经串口输出；无显示外设，只用 1 个 LED 作运行指示。
// 上电先由 ROMLoader 把程序从 InstructionROM 搬进内存，搬完 CPU 才开始取指执行。
// lab2 虽实例化了 Timer，但中断被关、译码未接（见下方），实际只有 UART 可用；
// 程序由构造参数选定（生成器传 say_goodbye.asmbin），串口 115200，板载 50MHz。
class Top(binaryFilename: String = "say_goodbye.asmbin") extends Module {
  val io = IO(new Bundle() {
    val tx = Output(Bool())
    val rx = Input(Bool())

    val led = Output(Bool())  // z710 has few LEDs, use one for running indicator
  })

  
  val clock_freq = 50_000_000

  val mem = Module(new Memory(Parameters.MemorySizeInWords))
  // val hdmi_display = Module(new HDMIDisplay)
  // val display = Module(new CharacterDisplay)
  val timer = Module(new Timer)
  val uart = Module(new Uart(frequency = clock_freq, baudRate = 115200))
  val dummy = Module(new Dummy)

  // display.io.bundle <> dummy.io.bundle
  // 先把从设备接到 Dummy 占位防悬空，下面真正的连接按 last-connect 覆盖
  mem.io.bundle <> dummy.io.bundle
  mem.io.debug_read_address := 0.U
  timer.io.bundle <> dummy.io.bundle
  uart.io.bundle <> dummy.io.bundle
  io.tx := uart.io.txd
  uart.io.rxd := io.rx

  val instruction_rom = Module(new InstructionROM(binaryFilename))
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity))

  rom_loader.io.rom_data := instruction_rom.io.data
  rom_loader.io.load_address := Parameters.EntryAddress
  instruction_rom.io.address := rom_loader.io.rom_address

  // CPU 时钟四分频：CPU_tick 每 4 个板载周期一个上升沿，CPU 以 1/4 时钟运行
  val CPU_clkdiv = RegInit(UInt(2.W),0.U)
  val CPU_tick = Wire(Bool())
  val CPU_next = Wire(UInt(2.W))
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)
  CPU_tick := CPU_clkdiv === 0.U
  CPU_clkdiv := CPU_next

  // 只有 CPU 在四分频时钟域（50MHz/4=12.5MHz）；UART 与 LED 计数跑 50MHz，
  // 波特率分频因此按 clock_freq=50MHz 计算。
  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    // cpu.io.interrupt_flag := Cat(uart.io.signal_interrupt, timer.io.signal_interrupt)

    // 该板中断有未明 bug，暂时关掉：interrupt_flag 恒 0，Timer/UART 中断不进 CPU
    cpu.io.interrupt_flag := 0.U

    cpu.io.csr_regs_debug_read_address := 0.U
    cpu.io.regs_debug_read_address := 0.U
    // cpu.io.debug_read_address := 0.U
    // cpu.io.memory_bundle.read_data := 0.U
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction

    // 程序未搬完：总线归 ROMLoader 写内存，CPU 的 instruction_valid=0 不执行
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      // deviceSelect 是地址高 3 位：2（0x4000_0000）选 UART，其余选内存
      // Timer 虽已实例化，但未进译码、只接 Dummy，实际用不上
      when(cpu.io.deviceSelect === 2.U) {
        cpu.io.memory_bundle <> uart.io.bundle
      }.otherwise {
        cpu.io.memory_bundle <> mem.io.bundle
      }
    }

    // 注意：下面这段与上面重复，按 last-connect 会覆盖上面的设备译码（给定代码，未改）
    // 后果：按此覆盖，0x4000_0000 的访问最终落到内存而非 UART，串口通路被截断。
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      cpu.io.memory_bundle <> mem.io.bundle
    }

    // 仿真时把写往 UART 的字符打到控制台，上板无作用
    when (uart.io.bundle.write_enable) {
      val the_char = cpu.io.memory_bundle.write_data(7, 0)
      printf(cf"${the_char.asUInt}%c")
    }
  }

  // LED 闪烁由板载时钟独立计数，CPU 卡死它也照闪，不能当作程序在跑的证据。
  // LED 每秒闪烁一次，作运行指示
  val led_count = RegInit(0.U(32.W))
  when (led_count >= clock_freq.U) {
    led_count := 0.U
  }.otherwise {
    led_count := led_count + 1.U
  }
  io.led := (led_count >= (clock_freq.U >> 1))



}

object VerilogGenerator extends App {
  (new ChiselStage).execute(
    Array("-X", "verilog", "-td", "verilog/z710v1.3"), 
    Seq(ChiselGeneratorAnnotation(() => new Top("say_goodbye.asmbin")))   // 固化进 ROM 的程序
  )
}
