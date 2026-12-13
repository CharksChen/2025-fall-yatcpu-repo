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
 * Top（lab2，Basys3 版）：整机顶层，把 CPU、内存、外设和板载器件组装成一台能上板的计算机。
 *
 * 这块板子：Digilent Basys3（Artix-7）。顶层引脚与板载外设的对应
 * （约束文件 vivado/basys3/basys3.xdc，生成 Verilog 后由 Vivado 按引脚名绑定）：
 *   clock（隐含）  板载 100MHz 晶振，W5 引脚；reset（隐含） 中央按键 U18。
 *   io.switch[15:0] 16 个拨码开关：调试用，选要查看的内存地址（见文末调试段）。
 *   io.led[15:0]    16 个 LED：显示开关选中地址处内存字的低/高半字。
 *   io.segs[7:0]、io.digit_mask[3:0] 四位数码管段线与选位线：
 *                   开关全关时显示 SYSU，任一开关拨上时以十六进制显示 LED 的值。
 *   io.hsync/vsync、io.rgb[11:0] VGA 接口：640x480 字符显示，rgb 每色 4 位。
 *   io.tx / io.rx   USB-UART 串口（xdc 里 tx 接 A18、rx 接 B18），115200 波特。
 *
 * 与 lab1 版 Top 的差异（lab2 新增中断体系，本文件只负责把线接上）：
 *   1. 新增 Timer（定时器）和 Uart 两个外设，串口引脚 tx/rx 引出到顶层；
 *   2. MMIO 译码从两种扩到四种：新增 deviceSelect=2 → UART、=4 → Timer；
 *   3. 新增中断连线：uart 与 timer 的 signal_interrupt 拼成 interrupt_flag 送 CPU，
 *      CPU 内部 CLINT 据此决定是否陷入中断处理程序；
 *   4. CPU 调试口从一个 debug_read_address 拆成寄存器堆、CSR 两个调试读地址；
 *   5. 一处退化：lab1 里 display.io.video_on 有接线，lab2 这里漏接了（见下文标注）。
 *
 * 时钟与复位：全设计只有一个板载时钟源。外设（内存、VGA、字符显示、ROM 加载器、
 * Timer、UART、数码管扫描）跑满速 100MHz；CPU 被单独放在四分频的派生时钟上
 * （见 CPU_clkdiv 段），有效主频 25MHz。Timer 的计数也按满速时钟走，
 * 所以定时中断的实际周期要用 100MHz 换算而不是 CPU 的 25MHz。
 * 复位是 Chisel Module 隐含的同步复位，按下中央按键全机回初态并重新加载程序。
 * 注意 xdc 里 create_clock 写的是 20ns 周期，与板载 100MHz 晶振（10ns）不一致，
 * 而 UART 的 frequency 参数按 100000000 填，两处口径不同，上板前值得核对。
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
 * MMIO 地址分配（lab2）：CPU 用访存地址高 3 位 deviceSelect=address[31:29] 选设备，
 * 本文件译码四种（软件侧基址定义见 csrc/mmio.h）：
 *   deviceSelect=1（0x20000000 起）→ CharacterDisplay 显存 VRAM，写 ASCII 上屏；
 *   deviceSelect=2（0x40000000 起）→ Uart，串口收发与中断使能；
 *   deviceSelect=4（0x80000000 起）→ Timer，计数/限值/使能寄存器；
 *   其余（0、3、5、6、7）→ Memory 主存，其中 0 段是正常主存，
 *   3/5/6/7 段落回主存属于地址别名，软件不应使用。
 * 注意：CPU.scala 把访存地址最高 3 位清零后才送上总线（deviceSelect
 * 单独引出选设备），所以外设收到的是段内偏移：软件写 0x80000004，
 * Timer 看到的是 0x4，与其内部小偏移精确比较正好对上。
 *
 * 可能的验收问题：
 * 1. CPU 为什么跑 25MHz、Timer 却按 100MHz 计时？——CPU 挂在四分频派生时钟上
 *    （100MHz/4），Timer 在 withClock 块外、跑满速时钟，写 limit 时要按 100MHz 换算。
 * 2. 两个中断源怎么区分？——Cat(uart, timer) 把 timer 放 bit0、uart 放 bit1，
 *    CLINT 见 bit0 置位报机器定时器中断（mcause=0x80000007），
 *    否则报机器外部中断（mcause=0x8000000B），timer 优先级更高。
 * 3. 程序是怎么进内存的？——InstructionROM 固化二进制，ROMLoader 上电逐字搬运到
 *    0x1000 起的主存，搬完拉高 load_finished 才放行 CPU 取指。
 * 4. Dummy 是干什么的？——永不发起读写的假主设备，先给每个外设总线口默认驱动
 *    （地址 0、写使能 0），CPU 选中某设备时条件连接再覆盖，避免输入悬空。
 * 5. 拨码开关怎么调试内存？——switch[15:1] 左移 2 位作字节地址，switch[0] 选
 *    低/高半字，LED 显示该半字、数码管显示其十六进制；开关全关时数码管显 SYSU。
 */

package board.basys3 // Basys3 板级包：本文件是该板的顶层，数码管子模块也在同包

import chisel3._ // Chisel 基础类型
import chisel3.experimental.ChiselEnum // 枚举类型支持（下面 BootStates 用，实际未被 Top 使用）
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage} // 生成 Verilog 的入口（文件末尾）
import chisel3.util._ // 工具函数：Mux、MuxLookup、Cat 等
import peripheral.{CharacterDisplay, Dummy, InstructionROM, Memory, ROMLoader, Uart, VGADisplay, Timer} // 外设：字符显示、假主设备、指令 ROM、主存、ROM 加载器、串口、VGA 时序、定时器（lab2 新增后两者中的 Uart/Timer）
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

    val tx = Output(Bool()) // 串口发送引脚（lab2 新增）：接板载 USB-UART 的发送端
    val rx = Input(Bool()) // 串口接收引脚（lab2 新增）：接板载 USB-UART 的接收端

  })

  val mem = Module(new Memory(Parameters.MemorySizeInWords)) // 主存：8192 个 32 位字（32KB），取指/数据/调试三读口
  val vga_display = Module(new VGADisplay) // VGA 时序发生器：产生 hsync/vsync 和当前像素坐标 x/y（满速时钟，内部再分频出像素节拍）
  val display = Module(new CharacterDisplay) // 字符显示器：内含显存和字库 ROM，按 x/y 输出像素颜色；CPU 经 MMIO 写显存
  val timer = Module(new Timer) // 定时器（lab2 新增）：满速时钟计数，到限值拉高中断请求
  val uart = Module(new Uart(frequency = 100000000, baudRate = 115200)) // 串口（lab2 新增）：按板载 100MHz 时钟算波特率分频，115200 波特
  val dummy = Module(new Dummy) // 假主设备：给各外设总线口提供默认驱动，避免输入悬空

  // 先把每个从设备总线接到 Dummy 上作默认连接（地址 0、写使能 0、读数据被丢弃）；
  // 后面 CPU 选中某设备时的条件连接会覆盖这里的默认连接（Chisel 后连优先）。
  display.io.bundle <> dummy.io.bundle // 字符显存默认不被访问
  mem.io.bundle <> dummy.io.bundle // 主存数据口默认不被访问
  mem.io.debug_read_address := 0.U // 调试读地址先给默认值 0（后面被开关地址覆盖，此行实际被覆盖、仅作兜底）
  timer.io.bundle <> dummy.io.bundle // 定时器默认不被访问（但计数照常跑，中断照常产生）
  uart.io.bundle <> dummy.io.bundle // 串口默认不被访问（接收照常进行）
  io.tx := uart.io.txd // 串口发送信号直达顶层 tx 引脚
  uart.io.rxd := io.rx // 顶层 rx 引脚直达串口接收端

  val instruction_rom = Module(new InstructionROM(binaryFilename)) // 指令 ROM：固化 tetris 程序，capacity 为其字数
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // ROM 加载器：上电后把 ROM 逐字搬进主存

  rom_loader.io.rom_data := instruction_rom.io.data // ROM 读出的数据喂给加载器
  rom_loader.io.load_address := Parameters.EntryAddress // 搬运目标起始地址 0x1000，与 CPU 复位 PC 入口一致
  instruction_rom.io.address := rom_loader.io.rom_address // 加载器逐字递增 ROM 读地址

  // CPU 四分频：两位计数器 0→1→2→3→0 轮转，CPU_tick 仅在计数为 0 时为高，
  // 即每 4 个板载时钟产生一个上升沿，CPU 有效主频 100MHz/4=25MHz。
  // 这是“派生时钟”而非时钟使能：CPU 寄存器只在这个慢时钟沿更新，
  // 外设（含 Timer/UART）仍在满速时钟下工作，跨时钟域信号靠电平保持多拍来被采样。
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U) // 分频计数器，复位为 0
  val CPU_tick = Wire(Bool()) // 分频后的 CPU 时钟波形（占空比 25%）
  val CPU_next = Wire(UInt(2.W)) // 计数器次态
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U) // 数到 3 回 0，否则加 1（模 4 计数）
  CPU_tick := CPU_clkdiv === 0.U // 计数为 0 的那一拍输出高电平，上升沿每 4 拍一次
  CPU_clkdiv := CPU_next // 计数器更新

  withClock(CPU_tick.asClock) { // 本块内实例化的模块改用四分频时钟（复位仍用隐含复位）
    val cpu = Module(new CPU) // RISC-V CPU 核（lab2 带 CSR/CLINT 中断体系）
    // 中断请求汇聚：Cat 高位在前，故 interrupt_flag[1]=串口、[0]=定时器，
    // 其余高位自动补 0 扩到 32 位；CLINT 优先认 bit0 的定时器中断。
    cpu.io.interrupt_flag := Cat(uart.io.signal_interrupt, timer.io.signal_interrupt)
    cpu.io.csr_regs_debug_read_address := 0.U // CSR 调试读地址固定 0，本板不引出 CSR 调试口
    cpu.io.regs_debug_read_address := 0.U // 寄存器堆调试读地址固定 0，本板不引出寄存器调试口
    cpu.io.instruction_valid := rom_loader.io.load_finished // 程序搬完才允许取指，加载期间冻结 PC
    mem.io.instruction_address := cpu.io.instruction_address // CPU 的 PC 送主存取指口（取指不走 MMIO 译码，恒从主存取）
    cpu.io.instruction := mem.io.instruction // 主存返回的指令字送回 CPU

    when(!rom_loader.io.load_finished) { // 阶段一：加载中，总线归 ROM 加载器
      rom_loader.io.bundle <> mem.io.bundle // 加载器主导主存数据口，逐字写入程序
      cpu.io.memory_bundle.read_data := 0.U // CPU 数据读口给 0 兜底（此时 CPU 被 instruction_valid 冻结）
    }.otherwise { // 阶段二：加载完成，总线归 CPU，按地址高 3 位译码选设备
      rom_loader.io.bundle.read_data := 0.U // 加载器读口给 0 兜底，它已退出总线
      when(cpu.io.deviceSelect === 4.U) { // 地址[31:29]=4，即 0x80000000 起：定时器
        cpu.io.memory_bundle <> timer.io.bundle // CPU 访存直达 Timer 寄存器（计数/限值/使能）
      }.elsewhen(cpu.io.deviceSelect === 2.U) { // 地址[31:29]=2，即 0x40000000 起：串口
        cpu.io.memory_bundle <> uart.io.bundle // CPU 访存直达 UART 寄存器（收发数据/中断使能）
      }.elsewhen(cpu.io.deviceSelect === 1.U) { // 地址[31:29]=1，即 0x20000000 起：显存 VRAM
        cpu.io.memory_bundle <> display.io.bundle // CPU 访存直达字符显存，写 ASCII 上屏
      }.otherwise { // 其余地址（0 段正常主存，3/5/6/7 段为别名）落回主存
        cpu.io.memory_bundle <> mem.io.bundle // CPU 访存直达主存数据口
      }
    }
  }

  display.io.x := vga_display.io.x // 当前像素横坐标送字符显示器，决定取哪个字符的哪一列
  display.io.y := vga_display.io.y // 当前像素纵坐标送字符显示器，决定取哪一行字符的哪一扫描行
  // 注意：lab1 这里还有一行 display.io.video_on := vga_display.io.video_on，
  // lab2 版漏接了，CharacterDisplay 的 video_on 输入无驱动，
  // 消隐区灭屏功能失效（且可能在生成 Verilog 时报未连接警告），见回报。

  io.hsync := vga_display.io.hsync // VGA 行同步直达顶层引脚
  io.vsync := vga_display.io.vsync // VGA 场同步直达顶层引脚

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
