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

/*
 * Top（lab1，Basys3 版）：整机顶层，把 CPU、内存、外设和板载器件组装成一台能上板的计算机。
 *
 * 这块板子：Digilent Basys3（Artix-7）。顶层引脚与板载外设的对应
 * （约束文件 vivado/basys3/basys3.xdc，生成 Verilog 后由 Vivado 按引脚名绑定）：
 *   clock（隐含）  板载 100MHz 晶振，W5 引脚；reset（隐含） 中央按键 U18。
 *   io.switch[15:0] 16 个拨码开关：调试用，选要查看的内存地址（见文末调试段）。
 *   io.led[15:0]    16 个 LED：显示开关选中地址处内存字的低/高半字。
 *   io.segs[7:0]、io.digit_mask[3:0] 四位数码管段线与选位线：
 *                   开关全关时显示 SYSU，任一开关拨上时以十六进制显示 LED 的值。
 *   io.hsync/vsync、io.rgb[11:0] VGA 接口：640x480 字符显示，rgb 每色 4 位。
 * lab1 没有串口和定时器（那是 lab2 新增的），CPU 也没有中断输入。
 *
 * 时钟与复位：全设计只有一个板载时钟源。外设（内存、VGA、字符显示、ROM 加载器、
 * 数码管扫描）跑满速 100MHz；CPU 被单独放在四分频的派生时钟上（见 CPU_clkdiv 段），
 * 有效主频 25MHz。复位是 Chisel Module 隐含的同步复位，按下中央按键全机回初态，
 * ROM 加载器会重新把程序搬进内存。注意 xdc 里 create_clock 写的是 20ns 周期，
 * 与板载 100MHz 晶振（10ns）不一致，时序约束偏松，上板前值得核对。
 *
 * 整机组装与启动流程：
 *   1. InstructionROM 里固化了 tetris.asmbin（俄罗斯方块程序，编译期读入资源文件）；
 *   2. 上电后 ROMLoader 在满速时钟下把 ROM 内容逐字写入 Memory，
 *      起始地址 Parameters.EntryAddress = 0x1000，与 CPU 复位后 PC 的入口一致；
 *   3. 加载期间 cpu.io.instruction_valid=0，CPU 取指被冻结，不会执行半截程序；
 *   4. 加载完成 load_finished=1 后，总线切换给 CPU，CPU 从 0x1000 开始执行。
 * Memory 容量 Parameters.MemorySizeInWords = 32768 字节 / 4 = 8192 个 32 位字，
 * 同时提供取指口、数据访存口和调试读口三个读通道。
 *
 * MMIO 地址分配（lab1）：CPU 用访存地址高 3 位 deviceSelect=address[31:29] 选设备，
 * 本文件只译码两种：deviceSelect=1（0x20000000 起）→ CharacterDisplay 显存（VRAM），
 * 程序往这个地址段写 ASCII 字符即可上屏；其余一切地址 → Memory 主存。
 * 也就是说 lab1 里 0x40000000（lab2 的 UART）、0x80000000（lab2 的 Timer）
 * 等地址都会落回主存别名区，写了不会有外设响应。
 *
 * 可能的验收问题：
 * 1. CPU 为什么跑 25MHz 而不是 100MHz？——CPU_clkdiv 两位计数器 0-3 轮转，
 *    CPU_tick 只在计数为 0 时为高、每 4 拍一个上升沿，withClock 把 CPU 挂在这个
 *    派生时钟上，100MHz/4=25MHz；外设仍满速，保证 VGA 像素时序和 ROM 加载速度。
 * 2. 程序是怎么进内存的？——InstructionROM 固化二进制，ROMLoader 上电后逐字搬运到
 *    0x1000 起的主存，搬完拉高 load_finished 才放行 CPU 取指。
 * 3. Dummy 是干什么的？——一个永不发起读写的“假主设备”，先给每个外设总线口
 *    一个默认驱动（地址 0、写使能 0），CPU 真正选中某设备时条件连接再覆盖，
 *    避免未选中设备的输入悬空。
 * 4. 拨码开关和 LED/数码管怎么调试内存？——switch[15:1] 左移 2 位作字节地址，
 *    switch[0] 选低/高半字，LED 显示该半字、数码管显示其十六进制；
 *    开关全关时数码管改显 SYSU。
 */

package board.basys3 // Basys3 板级包：本文件是该板的顶层，数码管子模块也在同包

import chisel3._ // Chisel 基础类型
import chisel3.experimental.ChiselEnum // 枚举类型支持（下面 BootStates 用，实际未被 Top 使用）
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage} // 生成 Verilog 的入口（文件末尾）
import chisel3.util._ // 工具函数：Mux、MuxLookup 等
import peripheral.{CharacterDisplay, Dummy, InstructionROM, Memory, ROMLoader, VGADisplay} // 外设：字符显示、假主设备、指令 ROM、主存、ROM 加载器、VGA 时序
import riscv._ // riscv 包：Parameters 等全局参数
import riscv.core.{CPU, ProgramCounter} // CPU 核（ProgramCounter 本文件未直接用，仅导入）

// 启动状态枚举（Init/Loading/Finished）：本文件里定义但未使用，
// 实际启动流程靠 ROMLoader 的 load_finished 一根信号区分“加载中/已完成”；
// 测试代码里有引用此枚举，故保留定义。
object BootStates extends ChiselEnum {
  val Init, Loading, Finished = Value
}

class Top extends Module { // 整机顶层模块，隐含 clock（100MHz 晶振）与 reset（中央按键）端口
  val binaryFilename = "tetris.asmbin" // 要固化进 InstructionROM 的程序：俄罗斯方块（src/main/resources 下）
  val io = IO(new Bundle { // 顶层引脚（名字经 Chisel 生成 io_ 前缀后与 xdc 对应）
    val switch = Input(UInt(16.W)) // 16 个拨码开关输入：调试选址用

    val segs = Output(UInt(8.W)) // 数码管 8 根段线输出（低有效）
    val digit_mask = Output(UInt(4.W)) // 数码管 4 根选位线输出（低有效，轮流拉低一位）

    val hsync = Output(Bool()) // VGA 行同步输出
    val vsync = Output(Bool()) // VGA 场同步输出
    val rgb = Output(UInt(12.W)) // VGA 颜色输出，每色 4 位（R/G/B 各 4 位经电阻网络转模拟）
    val led = Output(UInt(16.W)) // 16 个 LED 输出：显示调试半字

  })
  val vga_display = Module(new VGADisplay) // VGA 时序发生器：产生 hsync/vsync 和当前像素坐标 x/y（满速时钟，内部再分频出像素节拍）
  val display = Module(new CharacterDisplay) // 字符显示器：内含显存和字库 ROM，按 x/y 输出像素颜色；CPU 经 MMIO 写显存

  val mem = Module(new Memory(Parameters.MemorySizeInWords)) // 主存：8192 个 32 位字（32KB），取指/数据/调试三读口
  val dummy = Module(new Dummy) // 假主设备：给各外设总线口提供默认驱动，避免输入悬空

  // 先把每个从设备总线接到 Dummy 上作默认连接（地址 0、写使能 0、读数据被丢弃）；
  // 后面 CPU 选中某设备时的条件连接会覆盖这里的默认连接（Chisel 后连优先）。
  display.io.bundle <> dummy.io.bundle // 字符显存默认不被访问
  mem.io.bundle <> dummy.io.bundle // 主存数据口默认不被访问
  mem.io.debug_read_address := 0.U // 调试读地址先给默认值 0（后面被开关地址覆盖，此行实际被覆盖、仅作兜底）

  val instruction_rom = Module(new InstructionROM(binaryFilename)) // 指令 ROM：固化 tetris 程序，capacity 为其字数
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // ROM 加载器：上电后把 ROM 逐字搬进主存

  rom_loader.io.rom_data := instruction_rom.io.data // ROM 读出的数据喂给加载器
  rom_loader.io.load_address := Parameters.EntryAddress // 搬运目标起始地址 0x1000，与 CPU 复位 PC 入口一致
  instruction_rom.io.address := rom_loader.io.rom_address // 加载器逐字递增 ROM 读地址

  // CPU 四分频：两位计数器 0→1→2→3→0 轮转，CPU_tick 仅在计数为 0 时为高，
  // 即每 4 个板载时钟产生一个上升沿，CPU 有效主频 100MHz/4=25MHz。
  // 这是“派生时钟”而非时钟使能：CPU 寄存器只在这个慢时钟沿更新，
  // 外设仍在满速时钟下工作，跨时钟域信号靠电平保持多拍来被采样。
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U) // 分频计数器，复位为 0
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
  io.hsync := vga_display.io.hsync // VGA 行同步直达顶层引脚
  io.vsync := vga_display.io.vsync // VGA 场同步直达顶层引脚

  display.io.x := vga_display.io.x // 当前像素横坐标送字符显示器，决定取哪个字符的哪一列
  display.io.y := vga_display.io.y // 当前像素纵坐标送字符显示器，决定取哪一行字符的哪一扫描行
  display.io.video_on := vga_display.io.video_on // 可见区标志：消隐区强制输出黑（注：VGADisplay 内部此信号接法存疑，见回报）

  io.rgb := display.io.rgb // 字符显示器输出 24 位色，赋给 12 位引脚时截断取低 12 位；
  // 本设计只输出纯白 0xFFFFFF 或纯黑 0，截断后为 0xFFF/0x000，恰好对应每色 4 位全亮/全灭

  // 板上调试：拨码开关选内存地址，LED 与数码管显示该处内容，不干扰 CPU 运行
  mem.io.debug_read_address := io.switch(15, 1).asUInt << 2 // switch[15:1] 作字地址，左移 2 位换算成字节地址（覆盖前面的默认值 0）
  io.led := Mux( // 按 switch[0] 选显示调试字的哪一半
    io.switch(0), // switch[0]=1 选高半字
    mem.io.debug_read_data(31, 16).asUInt, // 高 16 位送 LED
    mem.io.debug_read_data(15, 0).asUInt, // switch[0]=0 选低 16 位送 LED
  )

  val onboard_display = Module(new OnboardDigitDisplay) // 数码管扫描发生器：每 65536 拍轮换选位
  io.digit_mask := onboard_display.io.digit_mask // 选位掩码直达数码管阳极引脚

  val sysu_logo = Module(new SYSULogo) // SYSU 字样段码发生器
  sysu_logo.io.digit_mask := io.digit_mask // 与扫描选位同步，扫到哪位送哪位字母段码

  val seg_mux = Module(new SegmentMux) // 十六进制数字扫描复用器
  seg_mux.io.digit_mask := io.digit_mask // 与扫描选位同步，扫到哪位挑哪 4 位数字
  seg_mux.io.numbers := io.led // 显示的 16 位数就是 LED 上的调试半字

  // 段码二选一：开关全关显示 SYSU，只要拨上任一开关就改显调试半字的十六进制
  io.segs := MuxLookup(
    io.switch, // 以 16 个开关的整体取值作查表索引
    seg_mux.io.segs, // 默认（开关非全零）：显示调试半字
    IndexedSeq(
      0.U -> sysu_logo.io.segs // 开关全为 0：显示 SYSU 字样
    )
  )
}

// Verilog 生成入口：运行此 App 把 Top 展开成 Verilog，输出到 verilog/basys3 目录，
// 再由 vivado/basys3 下的 tcl 脚本综合上板。-X verilog 指定输出语言，-td 指定目标目录。
object VerilogGenerator extends App {
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/basys3"), Seq(ChiselGeneratorAnnotation(() => new Top)))
}
