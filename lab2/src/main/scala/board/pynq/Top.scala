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
 * Top（lab2，PYNQ 版）：整机顶层，把 CPU、内存、HDMI 字符显示、串口和定时器
 * 组装成一台能上板的计算机。
 *
 * 这块板子：PYNQ-Z1/Z2（Zynq-7000，PL 侧跑本设计）。顶层引脚与板载外设的对应
 * （约束文件 vivado/pynq/pynq.xdc，生成 Verilog 后由 Vivado 按引脚名绑定）：
 *   clock（隐含）  板载 125MHz 时钟，H16 引脚，xdc 约束周期 8ns；
 *   reset（隐含）  按键 BTN0，D19 引脚。
 *   io.hdmi_clk_p/n、io.hdmi_data_p/n[2:0]  HDMI 发送口的 TMDS 差分对
 *                   （1 对时钟 + 3 对数据，分别承载蓝/绿/红通道的串行编码）；
 *   io.hdmi_hpdn    HDMI 热插拔检测相关引脚，本设计恒输出 1；
 *   io.tx / io.rx   串口收发，走 Pmod JA 排针（xdc 里 tx 接 Y17、rx 接 Y16），
 *                   需外接 USB-TTL 模块，115200 波特；
 *   io.led[3:0]     4 个 LED，本设计恒输出全亮，只作“已上电/已配置”指示。
 * 与 Basys3 版的差别：没有拨码开关、数码管和 VGA，显示走 HDMI，
 * 也就没有开关选址看内存的板上调试手段。
 * 注意 pynq.xdc 里还启用了 io_debug_step、io_debug_clk 等约束，
 * 但本 Top 并没有这些端口，Vivado 对找不到的端口会报错或警告，见回报。
 *
 * 与 lab1 版 Top 的差异（lab2 新增中断体系，本文件只负责把线接上）：
 *   1. 新增 Timer（定时器）和 Uart 两个外设，串口引脚 tx/rx 引出到顶层；
 *   2. MMIO 译码从两种扩到四种：新增 deviceSelect=2 → UART、=4 → Timer；
 *   3. 新增中断连线：uart 与 timer 的 signal_interrupt 拼成 interrupt_flag 送 CPU，
 *      CPU 内部 CLINT 据此决定是否陷入中断处理程序；
 *   4. CPU 调试口从一个 debug_read_address 拆成寄存器堆、CSR 两个调试读地址。
 * （Basys3 版 lab2 漏接的 display.io.video_on，在本文件里是接好的。）
 *
 * 时钟与复位：单一板载时钟源 125MHz。外设（内存、HDMI 时序、字符显示、
 * ROM 加载器、Timer、UART）跑满速；CPU 挂在四分频派生时钟上
 * （见 CPU_clkdiv 段），有效主频 125MHz/4 = 31.25MHz。
 * Timer 的计数按满速 125MHz 走，写 limit 换算周期时要用 125MHz 而非 CPU 主频；
 * UART 的 frequency 参数同样按 125000000 填，与板载时钟一致。
 * HDMI 像素时钟在 HDMIDisplay 内部产生：125MHz 五分频得 25MHz 像素节拍
 * （640x480@60 标准约 25.175MHz，这里取近似），再经 PLL 倍频出 TMDS 串行时钟。
 * 复位是 Chisel Module 隐含的同步复位，按下 BTN0 全机回初态并重新加载程序。
 *
 * 整机组装与启动流程（与 Basys3 版相同，只有固化程序不同）：
 *   1. InstructionROM 里固化了 hello.asmbin（hello world 程序）；
 *   2. 上电后 ROMLoader 在满速时钟下把 ROM 内容逐字写入 Memory，
 *      起始地址 Parameters.EntryAddress = 0x1000，与 CPU 复位后 PC 入口一致；
 *   3. 加载期间 cpu.io.instruction_valid=0，CPU 取指被冻结；
 *   4. 加载完成 load_finished=1 后总线切换给 CPU，CPU 从 0x1000 开始执行。
 * Memory 容量 Parameters.MemorySizeInWords = 32768 字节 / 4 = 8192 个 32 位字。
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
 * 1. CPU 主频多少、Timer 按多少计时？——CPU 是 125MHz 四分频的 31.25MHz，
 *    Timer 在 withClock 块外跑满速 125MHz，写 limit 要按 125MHz 换算。
 * 2. 两个中断源怎么区分？——Cat(uart, timer) 把 timer 放 bit0、uart 放 bit1，
 *    CLINT 见 bit0 置位报机器定时器中断（mcause=0x80000007），
 *    否则报机器外部中断（mcause=0x8000000B），timer 优先级更高。
 * 3. 程序怎么进内存？——InstructionROM 固化 hello.asmbin，ROMLoader 上电逐字
 *    搬运到 0x1000 起的主存，搬完拉高 load_finished 才放行 CPU 取指。
 * 4. 为什么 LED 恒亮、hdmi_hpdn 恒 1？——写死的常量：LED 作上电指示，
 *    hpdn 拉高表示本端就绪；本设计不读回任何板上状态信号。
 * 5. Dummy 是干什么的？——永不发起读写的假主设备，给每个外设总线口默认驱动，
 *    CPU 选中时条件连接再覆盖，避免输入悬空。
 */

package board.pynq // PYNQ 板级包：本文件是该板的顶层

import chisel3._ // Chisel 基础类型
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage} // 生成 Verilog 的入口（文件末尾）
import chisel3.util.Cat // 位拼接工具：把两个中断信号拼成 interrupt_flag
import peripheral._ // 外设全导入：HDMIDisplay、CharacterDisplay、Memory、Dummy、InstructionROM、ROMLoader、Timer、Uart 等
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

    val tx = Output(Bool()) // 串口发送引脚（lab2 新增）：走 Pmod JA 排针外接 USB-TTL
    val rx = Input(Bool()) // 串口接收引脚（lab2 新增）：走 Pmod JA 排针外接 USB-TTL

    val led = Output(UInt(4.W)) // 4 个 LED 输出，本设计恒全亮作上电指示
  })
  val mem = Module(new Memory(Parameters.MemorySizeInWords)) // 主存：8192 个 32 位字（32KB），取指/数据/调试三读口
  val hdmi_display = Module(new HDMIDisplay) // HDMI 显示控制器：像素时序、TMDS 编码、PLL 串行化都在内部
  val display = Module(new CharacterDisplay) // 字符显示器：内含显存和字库 ROM，按 x/y 输出 24 位像素颜色
  val timer = Module(new Timer) // 定时器（lab2 新增）：满速 125MHz 计数，到限值拉高中断请求
  val uart = Module(new Uart(frequency = 125000000, baudRate = 115200)) // 串口（lab2 新增）：按板载 125MHz 时钟算波特率分频，115200 波特
  val dummy = Module(new Dummy) // 假主设备：给各外设总线口提供默认驱动，避免输入悬空

  // 先把每个从设备总线接到 Dummy 上作默认连接（地址 0、写使能 0）；
  // 后面 CPU 选中某设备时的条件连接会覆盖这里的默认连接（Chisel 后连优先）。
  display.io.bundle <> dummy.io.bundle // 字符显存默认不被访问
  mem.io.bundle <> dummy.io.bundle // 主存数据口默认不被访问
  mem.io.debug_read_address := 0.U // 调试读地址固定 0：本板无开关选址调试，调试读口不用
  timer.io.bundle <> dummy.io.bundle // 定时器默认不被访问（但计数照常跑，中断照常产生）
  uart.io.bundle <> dummy.io.bundle // 串口默认不被访问（接收照常进行）
  io.tx := uart.io.txd // 串口发送信号直达顶层 tx 引脚
  uart.io.rxd := io.rx // 顶层 rx 引脚直达串口接收端

  val instruction_rom = Module(new InstructionROM(binaryFilename)) // 指令 ROM：固化 hello 程序，capacity 为其字数
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity)) // ROM 加载器：上电后把 ROM 逐字搬进主存

  rom_loader.io.rom_data := instruction_rom.io.data // ROM 读出的数据喂给加载器
  rom_loader.io.load_address := Parameters.EntryAddress // 搬运目标起始地址 0x1000，与 CPU 复位 PC 入口一致
  instruction_rom.io.address := rom_loader.io.rom_address // 加载器逐字递增 ROM 读地址

  // CPU 四分频：两位计数器 0→1→2→3→0 轮转，CPU_tick 仅在计数为 0 时为高，
  // 即每 4 个板载时钟产生一个上升沿，CPU 有效主频 125MHz/4=31.25MHz。
  // 这是“派生时钟”而非时钟使能：CPU 寄存器只在这个慢时钟沿更新，
  // 外设（含 Timer/UART）仍在满速时钟下工作，跨时钟域信号靠电平保持多拍来被采样。
  val CPU_clkdiv = RegInit(UInt(2.W),0.U) // 分频计数器，复位为 0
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
