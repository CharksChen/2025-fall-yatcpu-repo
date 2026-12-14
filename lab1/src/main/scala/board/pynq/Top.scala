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

package board.pynq

import chisel3._
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}
import peripheral._
import riscv.Parameters
import riscv.core.{CPU, ProgramCounter}

// PYNQ 顶层：CPU + 内存 + HDMI 字符显示，固化程序 hello.asmbin。
// 上电先由 ROMLoader 把程序从 InstructionROM 搬进内存，搬完 CPU 才开始取指执行。
// 无开关与数码管，4 个 LED 常亮。
// 换程序只需改 binaryFilename 并重新生成 Verilog；HDMI 时序与 TMDS 编码
// 都在 HDMIDisplay 内，本顶层只把 CharacterDisplay 的 rgb 喂给它。
class Top extends Module {
  val binaryFilename = "hello.asmbin"
  val io = IO(new Bundle() {
    val hdmi_clk_n = Output(Bool())
    val hdmi_clk_p = Output(Bool())
    val hdmi_data_n = Output(UInt(3.W))
    val hdmi_data_p = Output(UInt(3.W))
    val hdmi_hpdn = Output(Bool())

    val led = Output(UInt(4.W))
  })
  val hdmi_display = Module(new HDMIDisplay)
  val display = Module(new CharacterDisplay)
  val mem = Module(new Memory(Parameters.MemorySizeInWords))
  val dummy = Module(new Dummy)

  // 先把从设备接到 Dummy 占位防悬空，下面真正的连接按 last-connect 覆盖
  display.io.bundle <> dummy.io.bundle
  mem.io.bundle <> dummy.io.bundle
  mem.io.debug_read_address := 0.U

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

  // 只有 CPU 在四分频时钟域，内存与显示跑板载时钟。
  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    cpu.io.debug_read_address := 0.U
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction

    // 程序未搬完：总线归 ROMLoader 写内存，CPU 的 instruction_valid=0 不执行
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      // deviceSelect 是地址高 3 位：1（0x2000_0000）选字符显示，其余选内存
      when(cpu.io.deviceSelect === 1.U) {
        cpu.io.memory_bundle <> display.io.bundle
      }.otherwise {
        cpu.io.memory_bundle <> mem.io.bundle
      }
    }
  }

  // LED 恒亮只是上电指示，与 CPU 是否在执行无关。
  io.led := 15.U(4.W)

  // 坐标与 video_on 来自 HDMI 扫描时序，字符显存由 CPU 写 0x2000_0000 段填充。
  display.io.x := hdmi_display.io.x
  display.io.y := hdmi_display.io.y
  display.io.video_on := hdmi_display.io.video_on
  hdmi_display.io.rgb := display.io.rgb

  io.hdmi_hpdn := 1.U // HDMI 热插拔检测拉高
  io.hdmi_data_n := hdmi_display.io.TMDSdata_n
  io.hdmi_data_p := hdmi_display.io.TMDSdata_p
  io.hdmi_clk_n := hdmi_display.io.TMDSclk_n
  io.hdmi_clk_p := hdmi_display.io.TMDSclk_p
}

object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/pynq"), Seq(ChiselGeneratorAnnotation(() => new Top)))
}