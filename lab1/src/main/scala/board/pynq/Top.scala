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

/*
 * Top（lab1，PYNQ 版）：整机顶层，把 CPU、内存、HDMI 字符显示组装成一台能上板的计算机。
 *
 * 这块板子：PYNQ-Z1/Z2（Zynq-7000，PL 侧跑本设计）。顶层引脚与板载外设的对应
 * （约束文件 vivado/pynq/pynq.xdc，生成 Verilog 后由 Vivado 按引脚名绑定）：
 *   clock（隐含）  板载 125MHz 时钟，H16 引脚，xdc 约束周期 8ns；
 *   reset（隐含）  按键 BTN0，D19 引脚。
 *   io.hdmi_clk_p/n、io.hdmi_data_p/n[2:0]  HDMI 发送口的 TMDS 差分对
 *                   （1 对时钟 + 3 对数据，分别承载蓝/绿/红通道的串行编码）；
 *   io.hdmi_hpdn    HDMI 热插拔检测相关引脚，本设计恒输出 1；
 *   io.led[3:0]     4 个 LED，本设计恒输出全亮，只作“已上电/已配置”指示。
 * 与 Basys3 版的差别：没有拨码开关、数码管和 VGA，显示走 HDMI，
 * 也就没有开关选址看内存的板上调试手段；lab1 同样没有串口和定时器、无中断。
 * 注意 pynq.xdc 里还启用了 io_rx/io_tx、io_debug_step、io_debug_clk 等约束，
 * 但本 Top 并没有这些端口，Vivado 对找不到的端口会报错或警告，见回报。
 *
 * 时钟与复位：单一板载时钟源 125MHz。外设（内存、HDMI 时序、字符显示、
 * ROM 加载器）跑满速；CPU 挂在四分频派生时钟上（见 CPU_clkdiv 段），
 * 有效主频 125MHz/4 = 31.25MHz。HDMI 像素时钟在 HDMIDisplay 内部产生：
 * 125MHz 五分频得 25MHz 像素节拍（640x480@60 的标准像素时钟约 25.175MHz，
 * 这里取近似值），再经 PLL 倍频出 TMDS 串行时钟做 10:1 串行化，
 * 这些都在 HDMIDisplay 内部完成，本文件只接差分输出。
 * 复位是 Chisel Module 隐含的同步复位，按下 BTN0 全机回初态并重新加载程序。
 *
 * 整机组装与启动流程（与 Basys3 版相同，只有固化程序不同）：
 *   1. InstructionROM 里固化了 hello.asmbin（hello world 程序）；
 *   2. 上电后 ROMLoader 在满速时钟下把 ROM 内容逐字写入 Memory，
 *      起始地址 Parameters.EntryAddress = 0x1000，与 CPU 复位后 PC 入口一致；
 *   3. 加载期间 cpu.io.instruction_valid=0，CPU 取指被冻结；
 *   4. 加载完成 load_finished=1 后总线切换给 CPU，CPU 从 0x1000 开始执行，
 *      程序往显存写字符，HDMI 屏幕上显示出来。
 * Memory 容量 Parameters.MemorySizeInWords = 32768 字节 / 4 = 8192 个 32 位字。
 *
 * MMIO 地址分配（lab1）：CPU 用访存地址高 3 位 deviceSelect=address[31:29] 选设备，
 * 本文件只译码两种：deviceSelect=1（0x20000000 起）→ CharacterDisplay 显存 VRAM，
 * 写 ASCII 字符上屏；其余一切地址 → Memory 主存
 * （0x40000000/0x80000000 等 lab2 才有的外设段在 lab1 落回主存别名区）。
 *
 * 可能的验收问题：
 * 1. CPU 主频多少？——板载 125MHz 四分频，31.25MHz；外设满速，
 *    HDMI 像素时钟另在 HDMIDisplay 内五分频到 25MHz 再 PLL 倍频串行化。
 * 2. 为什么 LED 恒亮、hdmi_hpdn 恒 1？——都是写死的常量：LED 作上电指示，
 *    hpdn 拉高表示本端就绪；本设计不读回任何板上状态信号。
 * 3. 程序怎么进内存？——InstructionROM 固化 hello.asmbin，ROMLoader 上电逐字
 *    搬运到 0x1000 起的主存，搬完拉高 load_finished 才放行 CPU 取指。
 * 4. Dummy 是干什么的？——永不发起读写的假主设备，给每个外设总线口默认驱动，
 *    CPU 选中时条件连接再覆盖，避免输入悬空。
 */

package board.pynq // PYNQ 板级包：本文件是该板的顶层

import chisel3._ // Chisel 基础类型
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage} // 生成 Verilog 的入口（文件末尾）
import peripheral._ // 外设全导入：HDMIDisplay、CharacterDisplay、Memory、Dummy、InstructionROM、ROMLoader 等
import riscv.Parameters // 全局参数：内存容量、程序入口地址等
import riscv.core.{CPU, ProgramCounter} // CPU 核（ProgramCounter 本文件未直接用，仅导入）

class Top extends Module { // 整机顶层模块，隐含 clock（125MHz 板载时钟）与 reset（BTN0 按键）端口
  val binaryFilename = "hello.asmbin" // 要固化进 InstructionROM 的程序：hello world（src/main/resources 下）
  val io = IO(new Bundle() { // 顶层引脚（名字经 Chisel 生成 io_ 前缀后与 xdc 对应）
    val hdmi_clk_n = Output(Bool()) // HDMI TMDS 时钟差分对负端
    val hdmi_clk_p = Output(Bool()) // HDMI TMDS 时钟差分对正端
    val hdmi_data_n = Output(UInt(3.W)) // HDMI TMDS 数据差分对负端，3 通道（蓝/绿/红）
    val hdmi_data_p = Output(UInt(3.W)) // HDMI TMDS 数据差分对正端，3 通道（蓝/绿/红）
    val hdmi_hpdn = Output(Bool()) // HDMI 热插拔检测引脚，本设计恒输出 1

    val led = Output(UInt(4.W)) // 4 个 LED 输出，本设计恒全亮作上电指示
  })
  val hdmi_display = Module(new HDMIDisplay) // HDMI 显示控制器：像素时序、TMDS 编码、PLL 串行化都在内部
  val display = Module(new CharacterDisplay) // 字符显示器：内含显存和字库 ROM，按 x/y 输出 24 位像素颜色
  val mem = Module(new Memory(Parameters.MemorySizeInWords)) // 主存：8192 个 32 位字（32KB），取指/数据/调试三读口
  val dummy = Module(new Dummy) // 假主设备：给各外设总线口提供默认驱动，避免输入悬空

  // 先把每个从设备总线接到 Dummy 上作默认连接（地址 0、写使能 0）；
  // 后面 CPU 选中某设备时的条件连接会覆盖这里的默认连接（Chisel 后连优先）。
  display.io.bundle <> dummy.io.bundle // 字符显存默认不被访问
  mem.io.bundle <> dummy.io.bundle // 主存数据口默认不被访问
  mem.io.debug_read_address := 0.U // 调试读地址固定 0：本板无开关选址调试，调试读口不用

  val instruction_rom = Module(new InstructionROM(binaryFilename)) // 指令 ROM：固化 hello 程序，capacity 为其字数
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // ROM 加载器：上电后把 ROM 逐字搬进主存

  rom_loader.io.rom_data := instruction_rom.io.data // ROM 读出的数据喂给加载器
  rom_loader.io.load_address := Parameters.EntryAddress // 搬运目标起始地址 0x1000，与 CPU 复位 PC 入口一致
  instruction_rom.io.address := rom_loader.io.rom_address // 加载器逐字递增 ROM 读地址

  // CPU 四分频：两位计数器 0→1→2→3→0 轮转，CPU_tick 仅在计数为 0 时为高，
  // 即每 4 个板载时钟产生一个上升沿，CPU 有效主频 125MHz/4=31.25MHz。
  // 这是“派生时钟”而非时钟使能：CPU 寄存器只在这个慢时钟沿更新，外设仍满速工作。
  val CPU_clkdiv = RegInit(UInt(2.W),0.U) // 分频计数器，复位为 0
  val CPU_tick = Wire(Bool()) // 分频后的 CPU 时钟波形（占空比 25%）
  val CPU_next = Wire(UInt(2.W)) // 计数器次态
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U) // 数到 3 回 0，否则加 1（模 4 计数）
  CPU_tick := CPU_clkdiv === 0.U // 计数为 0 的那一拍输出高电平，上升沿每 4 拍一次
  CPU_clkdiv := CPU_next // 计数器更新

  withClock(CPU_tick.asClock) { // 本块内实例化的模块改用四分频时钟（复位仍用隐含复位）
    val cpu = Module(new CPU) // RISC-V CPU 核（lab1 无中断输入）
    cpu.io.debug_read_address := 0.U // 寄存器堆调试读地址固定 0，本板不引出寄存器调试口
    cpu.io.instruction_valid := rom_loader.io.load_finished // 程序搬完才允许取指，加载期间冻结 PC
    mem.io.instruction_address := cpu.io.instruction_address // CPU 的 PC 送主存取指口（取指不走 MMIO 译码，恒从主存取）
    cpu.io.instruction := mem.io.instruction // 主存返回的指令字送回 CPU

    when(!rom_loader.io.load_finished) { // 阶段一：加载中，总线归 ROM 加载器
      rom_loader.io.bundle <> mem.io.bundle // 加载器主导主存数据口，逐字写入程序
      cpu.io.memory_bundle.read_data := 0.U // CPU 数据读口给 0 兜底（此时 CPU 被 instruction_valid 冻结）
    }.otherwise { // 阶段二：加载完成，总线归 CPU，按地址高位译码选设备
      rom_loader.io.bundle.read_data := 0.U // 加载器读口给 0 兜底，它已退出总线
      when(cpu.io.deviceSelect === 1.U) { // 地址[31:29]=1，即 0x20000000 起：显存 VRAM
        cpu.io.memory_bundle <> display.io.bundle // CPU 访存直达字符显存，写 ASCII 上屏
      }.otherwise { // 其余所有地址（含 lab2 才有的 UART/Timer 段）都落回主存
        cpu.io.memory_bundle <> mem.io.bundle // CPU 访存直达主存数据口
      }
    }
  }

  io.led := 15.U(4.W) // 4 个 LED 恒全亮（15 即二进制 1111），只作上电/配置成功指示

  display.io.x := hdmi_display.io.x // 当前像素横坐标送字符显示器，决定取哪个字符的哪一列
  display.io.y := hdmi_display.io.y // 当前像素纵坐标送字符显示器，决定取哪一行字符的哪一扫描行
  display.io.video_on := hdmi_display.io.video_on // 可见区标志：消隐区强制输出黑
  hdmi_display.io.rgb := display.io.rgb // 字符显示器的 24 位像素色送 HDMI 控制器做 TMDS 编码

  io.hdmi_hpdn := 1.U // 热插拔检测引脚恒拉高，表示本端就绪
  io.hdmi_data_n := hdmi_display.io.TMDSdata_n // TMDS 数据差分负端直达顶层引脚
  io.hdmi_data_p := hdmi_display.io.TMDSdata_p // TMDS 数据差分正端直达顶层引脚
  io.hdmi_clk_n := hdmi_display.io.TMDSclk_n // TMDS 时钟差分负端直达顶层引脚
  io.hdmi_clk_p := hdmi_display.io.TMDSclk_p // TMDS 时钟差分正端直达顶层引脚
}

// Verilog 生成入口：运行此 App 把 Top 展开成 Verilog，输出到 verilog/pynq 目录，
// 再由 vivado/pynq 下的 tcl 脚本综合上板。-X verilog 指定输出语言，-td 指定目标目录。
object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/pynq"), Seq(ChiselGeneratorAnnotation(() => new Top)))
}
