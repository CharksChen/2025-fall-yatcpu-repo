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

package board.z710

import chisel3._
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}
import chisel3.util.Cat
import peripheral._
import riscv.Parameters
import riscv.core.{CPU, ProgramCounter}

// Zybo Z7-10（z710）顶层：CPU + 内存 + UART，默认程序 say_goodbye.asmbin，
// 经串口输出；无显示外设，只用 1 个 LED 作运行指示。
// 上电先由 ROMLoader 把程序从 InstructionROM 搬进内存，搬完 CPU 才开始取指执行。
// lab2 启用了 Timer：0x8000_0000 段访问它，到期经 interrupt_flag bit0 通知 CPU，
// UART 中断走 bit1。程序仍由构造参数选定，生成器传 say_goodbye.asmbin。
class Top(binaryFilename: String = "say_goodbye.asmbin") extends Module {
  val io = IO(new Bundle() {
    val tx = Output(Bool())
    val rx = Input(Bool())

    val led = Output(Bool())  // z710 has few LEDs, use one for running indicator
  })

  // 参考时钟 125MHz 已在 clock_control.v 里五分频到 25MHz，避免时序裕量为负
  val clock_freq = 25_000_000 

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

  // 只有 CPU 在四分频时钟域（25MHz/4）；Timer/UART 跑 25MHz，
  // Timer 的 limit 因此按 25MHz 周期数设定，与 CPU 主频无关。
  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    cpu.io.interrupt_flag := Cat(uart.io.signal_interrupt, timer.io.signal_interrupt) // 中断标志：bit0=Timer、bit1=UART（Cat 高位在左）
    cpu.io.csr_regs_debug_read_address := 0.U
    cpu.io.regs_debug_read_address := 0.U
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction

    // 程序未搬完：总线归 ROMLoader 写内存，CPU 的 instruction_valid=0 不执行
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      // deviceSelect 是地址高 3 位：4（0x8000_0000）=Timer，2（0x4000_0000）=UART，
      // 其余选内存；进外设的地址已清掉高 3 位，只剩偏移
      when(cpu.io.deviceSelect === 4.U) {
        cpu.io.memory_bundle <> timer.io.bundle
      }.elsewhen(cpu.io.deviceSelect === 2.U) {
        cpu.io.memory_bundle <> uart.io.bundle
      }.otherwise {
        cpu.io.memory_bundle <> mem.io.bundle
      }
    }

    // 真正的串口输出走 io.tx 引脚；下面的 printf 只是仿真日志。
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
    Array("-X", "verilog", "-td", "verilog/z710"), 
    Seq(ChiselGeneratorAnnotation(() => new Top("say_goodbye.asmbin")))   // 固化进 ROM 的程序
  )
}