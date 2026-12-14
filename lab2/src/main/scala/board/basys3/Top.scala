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

package board.basys3

import chisel3._
import chisel3.experimental.ChiselEnum
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}
import chisel3.util._
import peripheral.{CharacterDisplay, Dummy, InstructionROM, Memory, ROMLoader, Uart, VGADisplay, Timer}
import riscv._
import riscv.core.{CPU, ProgramCounter}

object BootStates extends ChiselEnum {
  val Init, Loading, Finished = Value
}

// Basys3 顶层（lab2）：CPU + 内存 + VGA 字符显示 + Timer/UART，固化程序 tetris.asmbin。
// 上电先由 ROMLoader 把程序从 InstructionROM 搬进内存，搬完 CPU 才开始取指执行。
// 拨码开关选内存调试地址，LED 与数码管显示读到的值；开关全关时数码管显示 SYSU。
// 换程序只需改 binaryFilename 指向另一个 .asmbin 并重新生成 Verilog；
// ROM 容量由文件大小决定，ROMLoader 按 capacity 搬完整段程序。
class Top extends Module {
  val binaryFilename = "tetris.asmbin"
  val io = IO(new Bundle {
    val switch = Input(UInt(16.W))

    val segs = Output(UInt(8.W))
    val digit_mask = Output(UInt(4.W))

    val hsync = Output(Bool())
    val vsync = Output(Bool())
    val rgb = Output(UInt(12.W))
    val led = Output(UInt(16.W))

    val tx = Output(Bool())
    val rx = Input(Bool())

  })

  val mem = Module(new Memory(Parameters.MemorySizeInWords))
  val vga_display = Module(new VGADisplay)
  val display = Module(new CharacterDisplay)
  val timer = Module(new Timer)
  val uart = Module(new Uart(frequency = 100000000, baudRate = 115200))
  val dummy = Module(new Dummy)

  // 先把从设备接到 Dummy 占位防悬空，下面真正的连接按 last-connect 覆盖
  display.io.bundle <> dummy.io.bundle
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
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U)
  val CPU_tick = Wire(Bool())
  val CPU_next = Wire(UInt(2.W))
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)
  CPU_tick := CPU_clkdiv === 0.U
  CPU_clkdiv := CPU_next

  // 只有 CPU 在四分频时钟域；内存、显示、Timer、UART 跑板载 100MHz，
  // 故 UART 波特率参数填 100000000，Timer 周期也按板载周期计。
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
      // 1（0x2000_0000）=字符显示，其余选内存；进外设的地址已清掉高 3 位，只剩偏移
      when(cpu.io.deviceSelect === 4.U) {
        cpu.io.memory_bundle <> timer.io.bundle
      }.elsewhen(cpu.io.deviceSelect === 2.U) {
        cpu.io.memory_bundle <> uart.io.bundle
      }.elsewhen(cpu.io.deviceSelect === 1.U) {
        cpu.io.memory_bundle <> display.io.bundle
      }.otherwise {
        cpu.io.memory_bundle <> mem.io.bundle
      }
    }
  }

  // 已修复：补接 display.io.video_on（lab2 给定代码漏接，lab1 原有此连接），
  // 供 CharacterDisplay 区分 640×480 有效显示区与消隐区。
  display.io.x := vga_display.io.x
  display.io.y := vga_display.io.y
  display.io.video_on := vga_display.io.video_on

  io.hsync := vga_display.io.hsync
  io.vsync := vga_display.io.vsync

  io.rgb := display.io.rgb

  // 调试读走内存的独立端口，不与 CPU 抢总线，拨开关不影响程序运行。
  // 调试读：开关高 15 位作字地址，switch(0) 选 LED 显示高/低 16 位
  mem.io.debug_read_address := io.switch(15, 1).asUInt << 2
  io.led := Mux(
    io.switch(0),
    mem.io.debug_read_data(31, 16).asUInt,
    mem.io.debug_read_data(15, 0).asUInt,
  )

  val onboard_display = Module(new OnboardDigitDisplay)
  io.digit_mask := onboard_display.io.digit_mask

  val sysu_logo = Module(new SYSULogo)
  sysu_logo.io.digit_mask := io.digit_mask

  val seg_mux = Module(new SegmentMux)
  seg_mux.io.digit_mask := io.digit_mask
  seg_mux.io.numbers := io.led

  // SYSU 是纯硬件生成的（见 SYSULogo），亮起不代表 CPU 已在跑程序。
  // 开关全关显示 SYSU，否则以十六进制显示调试值（与 LED 相同）
  io.segs := MuxLookup(
    io.switch,
    seg_mux.io.segs,
    IndexedSeq(
      0.U -> sysu_logo.io.segs
    )
  )
}

object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/basys3"), Seq(ChiselGeneratorAnnotation(() => new Top)))
}