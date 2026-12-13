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
 * 文件头说明 · lab1 z710v1.3（Zynq7010 FPGA v1.3 板） 板级顶层 Top.scala
 * 作用：把单周期 CPU、片上 Memory、UART、InstructionROM 与 ROMLoader 组装成能上板运行的完整系统；
 *  本文件本身不实现指令执行，只负责实例化、连线、时钟分频、地址译码（MMIO 路由）和引脚引出。
 * 顶层引脚（io 之外还有 Chisel Module 隐含的 clock 与 reset，生成 Verilog 后是 clock/reset 端口）：
 *  io.tx 输出：UART 发送线，接到板上串口通路（具体引脚/PS 转发由 Vivado 工程的 tcl/xdc 决定，不在本文件）；
 *  io.rx 输入：UART 接收线；io.led 输出：约 1 秒周期闪烁的运行指示灯。
 * 时钟与复位：板上时钟 50 MHz，经 Vivado 工程里的 clock_control.v 只做开关门控（clk_out = clk_in 与 clk_enable 相与，不分频）
 *  本文件内再用 2 位计数器把 CPU 时钟四分频（见 CPU_clkdiv 段），CPU 实际约 12.5 MHz，一条指令一拍；
 *  Memory/UART/ROMLoader 等外设仍跑顶层时钟，只有 CPU 被 withClock 切到分频时钟；reset 为隐含复位，
 *  withClock 只换时钟不换复位，各 RegInit 寄存器在复位时回到初值（如 PC 回到入口地址 0x1000）。
 * 启动流程：上电后 ROMLoader 先把 InstructionROM 里 binaryFilename（默认 say_goodbye.asmbin）的程序逐字搬进 Memory
 *  的 0x1000 起始处；搬运期间 instruction_valid=0，CPU 不取指；load_finished 拉高后 CPU 才开始从 0x1000 取指执行。
 * 地址映射（MMIO）：CPU 用访存地址最高 3 位作 deviceSelect（SlaveDeviceCountBits=3，见 riscv/Parameters.scala 与
 *  riscv/core/CPU.scala），且送到外设的 memory_bundle.address 已把最高 3 位清零，所以外设只看到低位偏移：
 *  deviceSelect=0（0x0000_0000 段）→ Memory（32 KiB，即 8192 个字）；=2（0x4000_0000 段）→ UART。本 lab 无 Timer。
 *  UART 内部偏移：读 0x4=波特率、读 0xC=接收数据，写 0x8=中断开关、写 0x10=发送数据（见 peripheral/UART.scala）。
 *  clock_freq=50_000_000 即进入本 Top 的时钟频率，UART 波特率与 LED 计数都按 50 MHz 算。
 *  与 z710 版（125 MHz 五分频到 25 MHz）不同，验收时别把两块板的时钟说混。
 * 与 lab2 版差异：lab1 没有 Timer、没有 CSR/中断，CPU 调试口只有一组 debug_read_* 且在此接 0（上板不用调试口）。
 * 已知问题（疑似上游遗留 bug，验收时要能说清）：下面有两段几乎重复的 when(!load_finished) 总线连接，
 *  第二段在加载完成后无条件把 CPU 接到 Memory。按 Chisel 后赋值覆盖语义，它覆盖了第一段里
 *  deviceSelect=2 时 CPU 读数据来自 UART 的连接：CPU 读 UART 时读到的其实是 Memory 的数据；但第一段
 *  驱动 UART 输入（地址/写使能/写数据）的连接没被第二段取消，所以写 UART 发送寄存器仍能把字符发出去
 *  （这也是板上打印看起来正常的原因），代价是同一次写也会落进 Memory 的段内偏移地址。详见第二段处注释。
 * 可能的验收问题：
 *  Q1：程序是怎么进内存、CPU 何时开始跑？A：ROMLoader 把 ROM 中的 asmbin 搬到 Memory 的 0x1000，load_finished
 *  拉高后 instruction_valid=1，CPU 才从入口地址 0x1000 取指。
 *  Q2：为什么 CPU 要四分频、外设不分？A：单周期 CPU 一拍要走完取指到写回全通路，降频保证时序收敛；
 *  UART 波特率等按顶层时钟计算，所以外设保持顶层时钟，只把 CPU 切到 CPU_tick。
 *  Q3：Dummy 是干什么的？A：它是一个永不读写的主设备，给每个从设备总线提供默认的空闲驱动（地址 0、写使能 0），
 *  保证未被 CPU/ROMLoader 选中的外设输入也有确定值，不悬空；真正的连接靠后面条件连接覆盖它。
 *  Q4：程序写 0x4000_0010 会发生什么？A：最高 3 位为 2，deviceSelect=2 路由到 UART，偏移 0x10 是发送寄存器，
 *  写入的低字节经 io.tx 以 115200 波特率发出。
 */

// 包名 board.z710v1_3：目录名带点（z710v1.3）不能直接作包名，故包名用下划线；与 z710 包靠包名区分。
package board.z710v1_3

import chisel3._  // Chisel 基础库：Module、IO、RegInit、when、:= 与 <> 连接等。
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}  // Chisel 生成器相关：文件末尾 VerilogGenerator 用它把 Top 生成为 Verilog。
import chisel3.util.Cat  // Cat 是位拼接工具；本文件有效代码里没用到（只出现在被注释掉的中断连线里），属冗余导入。
import peripheral._  // 外设包：Memory、Uart、Dummy、InstructionROM、ROMLoader 都从这里来。
import riscv.Parameters  // 全局参数：内存大小、入口地址 0x1000 等（见 riscv/Parameters.scala）。
import riscv.core.{CPU, ProgramCounter}  // CPU 本体；ProgramCounter 本文件未直接使用（PC 在 CPU 内部），属冗余导入。

// ---- 顶层模块：组装 CPU + Memory + UART + ROM 加载通路 ----
class Top(binaryFilename: String = "say_goodbye.asmbin") extends Module {  // 顶层类，参数 binaryFilename 是要烧进 ROM 的程序二进制，默认 say_goodbye.asmbin。
  val io = IO(new Bundle() {  // 顶层引脚束（另有隐含 clock/reset）：只有串口与一颗 LED，时钟/复位/引脚分配在 Vivado 工程里接。
    val tx = Output(Bool())  // UART 发送输出：CPU 写 UART 发送寄存器的数据经此脚串行发出。
    val rx = Input(Bool())  // UART 接收输入：外部串口数据经此脚进入 UART 接收器。

    val led = Output(Bool())  // z710 has few LEDs, use one for running indicator  // 注释原文：z710 板 LED 不多，拿一颗作运行指示灯；下面 LED 段让它约每秒闪一次，证明时钟在跑。
  })

  
  // 本板顶层时钟 50 MHz（板上晶振经 clock_control.v 开关门控后直入，不分频）；
  // clock_freq 必须与实际时钟一致，UART 波特率与 LED 一秒计数都以它为基准。
  val clock_freq = 50_000_000  // 顶层时钟频率 50 MHz：UART 波特率分频与 LED 一秒计数都以它为基准，写错则波特率与闪烁全错。

  // ---- 实例化外设：Memory（程序与数据共用）、UART、Dummy（默认空闲主设备） ----
  // HDMI/字符显示/Timer 三行被注释掉：本板不用显示，lab1 也没有 Timer，故不实例化。
  val mem = Module(new Memory(Parameters.MemorySizeInWords))  // 片上内存：容量 Parameters.MemorySizeInWords=8192 个字（32 KiB），程序与数据共用，指令口与数据口分开引出。
  // val hdmi_display = Module(new HDMIDisplay)  // 被注释：HDMI 显示本板不用，不实例化。
  // val display = Module(new CharacterDisplay)  // 被注释：字符显示本板不用，不实例化。
  // val timer = Module(new Timer)  // 被注释：lab1 没有 Timer（lab2 才加），此行是预留占位。
  val uart = Module(new Uart(frequency = clock_freq, baudRate = 115200)) // 31M or 32M is good, 33M more error  // UART：按顶层时钟 50 MHz、波特率 115200 实例化；行尾原注释说 31M/32M 较好、33M 误差更大，是早期调时钟的残留备注，与当前 50 MHz 不符，勿当现行参数。
  val dummy = Module(new Dummy)  // Dummy：永不发起读写的主设备，专门给从设备总线提供默认空闲驱动。

  // ---- 给每个从设备总线一个默认驱动：先全部接到 Dummy（永不读写），后面再用条件连接覆盖 ----
  // 这样未被选中的外设输入也有确定值（地址 0、写使能 0），Chisel 要求每个输入都有驱动。
  // display.io.bundle <> dummy.io.bundle  // 被注释：显示设备未实例化，其默认连接一并注释。
  mem.io.bundle <> dummy.io.bundle  // Memory 数据口先接 Dummy 占位；加载期被 ROMLoader 覆盖、运行期被 CPU 覆盖。
  mem.io.debug_read_address := 0.U  // Memory 调试读地址接 0：上板不用内存调试口，但输入不能悬空，故给常数。
  // timer.io.bundle <> dummy.io.bundle  // 被注释：Timer 未实例化，其默认连接一并注释。
  uart.io.bundle <> dummy.io.bundle  // UART 总线先接 Dummy 占位；CPU 访问 0x4000_0000 段时被第一段路由覆盖（但读回通路被第二段覆盖，见下）。
  io.tx := uart.io.txd  // UART 发送线引到顶层 tx 引脚（本板经 PL 引到 UART3 接口，可直连 USB 串口）。
  uart.io.rxd := io.rx  // 顶层 rx 引脚喂给 UART 接收器。

  // ---- 程序加载通路：InstructionROM 存 asmbin 程序，ROMLoader 上电后把它搬进 Memory ----
  val instruction_rom = Module(new InstructionROM(binaryFilename))  // 指令 ROM：生成时把 binaryFilename 的 asmbin 读入并固化为 ROM 初值，capacity 是程序字数（含末尾补的 nop）。
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity))  // ROM 加载器：按 ROM 容量逐字搬运，搬完拉高 load_finished。

  rom_loader.io.rom_data := instruction_rom.io.data  // ROM 读出的数据喂给加载器，作为写入 Memory 的数据。
  rom_loader.io.load_address := Parameters.EntryAddress  // 加载起始地址 = 入口地址 0x1000，与 CPU 复位后 PC 的初值一致，程序从这里开始执行。
  instruction_rom.io.address := rom_loader.io.rom_address  // 加载器给出当前搬运的字序号作为 ROM 读地址，逐字顺序读取。

  // ---- CPU 时钟四分频：2 位计数器 0→1→2→3 循环，CPU_tick 只在计数为 0 时为高 ----
  // CPU_tick 作为时钟时上升沿每 4 个顶层周期出现一次，CPU 实际 50 MHz/4=12.5 MHz；外设仍跑 50 MHz。
  val CPU_clkdiv = RegInit(UInt(2.W),0.U)  // 分频计数寄存器：2 位，复位为 0，在顶层时钟下循环计数。
  val CPU_tick = Wire(Bool())  // 分频后的 CPU 时钟信号（布尔量，后面 asClock 转成时钟）。
  val CPU_next = Wire(UInt(2.W))  // 计数器下一值信号，单独拉出来写是组合逻辑的常见写法。
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)  // 计数到 3 回到 0，否则加 1：实现模 4 计数，即四分频。
  CPU_tick := CPU_clkdiv === 0.U  // 计数为 0 的那一拍 CPU_tick 为高：占空比 1/4，上升沿每 4 拍一次，CPU 每 4 个顶层周期执行一条指令。
  CPU_clkdiv := CPU_next  // 计数寄存器在顶层时钟上升沿更新为下一值。

  // withClock 把花括号内实例化的 CPU 切到分频时钟；复位仍是顶层隐含 reset，不随之改变。
  withClock(CPU_tick.asClock) {  // 花括号内实例化的模块改用 CPU_tick 作时钟；外面的外设不受影响，仍用顶层 50 MHz。
    val cpu = Module(new CPU)  // CPU 本体在分频时钟域实例化（12.5 MHz）。
    // cpu.io.interrupt_flag := Cat(uart.io.signal_interrupt, timer.io.signal_interrupt)  // 被注释：lab1 CPU 没有 interrupt_flag 输入，此行是 lab2 中断连线的预留/残留，取消注释也编不过。
    // cpu.io.csr_regs_debug_read_address := 0.U  // 被注释：lab1 没有 CSR 调试口，此行同样是 lab2 的残留。
    // cpu.io.regs_debug_read_address := 0.U  // 被注释：lab1 的寄存器调试口叫 debug_read_address（见下一行），此行是 lab2 的命名残留。
    cpu.io.debug_read_address := 0.U  // CPU 寄存器调试读地址接 0：上板不用调试口，给常数防悬空（读出的数据也就无人使用）。
    // cpu.io.memory_bundle.read_data := 0.U  // 被注释的残留行：CPU 读数据在下面总线仲裁里给驱动，不需要在此接 0。
  // 取指通路：Memory 的指令口按 CPU 给的 PC 出指令；加载未完成时 instruction_valid=0，CPU 不推进。
    cpu.io.instruction_valid := rom_loader.io.load_finished  // 指令有效 = 加载完成：搬运期间为 0，CPU 的 PC 不推进，等程序就位才开始执行。
    mem.io.instruction_address := cpu.io.instruction_address  // CPU 的 PC 送到 Memory 指令口作取指地址。
    cpu.io.instruction := mem.io.instruction  // Memory 指令口读出的指令字送回 CPU（与数据口共用同一片内存、不同读口）。

  // ---- 数据总线仲裁（第一段）：加载期 ROMLoader 独占 Memory，CPU 读数据给 0；加载完按 deviceSelect 路由 ----
    when(!rom_loader.io.load_finished) {  // 加载未完成时：总线归加载器，CPU 不参与访存。
      rom_loader.io.bundle <> mem.io.bundle  // 加载器整束接 Memory 数据口：逐字把 ROM 程序写到 0x1000 起的地址。
      cpu.io.memory_bundle.read_data := 0.U  // 加载期 CPU 读数据给 0，避免 CPU 读到搬运中间态（反正此时不执行）。
    }.otherwise {  // 加载完成后：总线改归 CPU，并按 deviceSelect 选设备；同时加载器读数据接 0 防悬空。
      rom_loader.io.bundle.read_data := 0.U  // 加载器已退场，其 bundle 的读数据输入给常数 0（写侧信号由加载器自身在完成后保持不写）。
      when(cpu.io.deviceSelect === 2.U) {  // deviceSelect=2 即地址最高 3 位为 010，0x4000_0000 段，路由到 UART。
        cpu.io.memory_bundle <> uart.io.bundle  // CPU 访存口整束接 UART：偏移 0x10 写发送、0xC 读接收、0x4 读波特率、0x8 写中断开关。
      }.otherwise {  // 其余 deviceSelect（含 0 的普通内存段）一律落到 Memory。
        cpu.io.memory_bundle <> mem.io.bundle  // CPU 访存口整束接 Memory 数据口，读写普通内存。
      }
    }

  // [疑似遗留 bug] 第二段与第一段重复：加载完成后无条件把 CPU 接到 Memory。按 Chisel 后赋值覆盖，
  // 它覆盖第一段 deviceSelect=2 时 CPU 读数据来自 UART 的连接（读 UART 实际读到 Memory），但不取消
  // 第一段对 UART 输入的驱动，所以写 UART 仍能发送、同时也会写进 Memory 段内偏移地址。疑似上游复制
  // 粘贴后忘了删的死代码/错误代码；lab2 的 z710 版已无此第二段，但本板 lab2 版仍保留。本次只注释、不改代码。
    when(!rom_loader.io.load_finished) {  // [重复段] 条件与第一段相同，见上方整行注释：这一段本不该存在，疑似遗留 bug。
      rom_loader.io.bundle <> mem.io.bundle  // 与第一段加载期连接重复：同一连接写两遍，结果不变。
      cpu.io.memory_bundle.read_data := 0.U  // 与第一段重复：加载期 CPU 读数据给 0。
    }.otherwise {  // 加载完成后进入此分支，与第一段的 otherwise 同时成立，后赋值覆盖先赋值。
      rom_loader.io.bundle.read_data := 0.U  // 与第一段重复：加载器读数据接 0。
      cpu.io.memory_bundle <> mem.io.bundle  // 无条件把 CPU 接到 Memory：覆盖第一段 deviceSelect=2 时的 UART 读回通路，是本文件最值得验收时点明的问题。
    }

  // 仿真打印：UART 被写时把写数据低字节以字符形式 printf 出来（仅仿真可见，上板综合时忽略）。
    when (uart.io.bundle.write_enable) {  // UART 总线写使能有效时触发仿真打印（注意第二段覆盖后此信号仍由第一段驱动，故打印/发送仍发生）。
      val the_char = cpu.io.memory_bundle.write_data(7, 0)  // 取 CPU 写数据的低 8 位，即要发送的字符字节。
      printf(cf"${the_char.asUInt}%c")  // 以字符格式打印该字节（cf 插值格式化）；仅仿真，综合上板时此语句被忽略。
    }
  }

  // 注释原文：LED 每秒闪一次。下面计数器按顶层时钟数满 clock_freq（50 MHz 即 1 秒）清零，
  // 前半周期灭、后半周期亮，肉眼看到约 1 秒周期闪烁，证明板上时钟在跑。
  // LED, blinks every second
  val led_count = RegInit(0.U(32.W))  // LED 计数寄存器：32 位足够数到 50_000_000，复位为 0，跑在顶层时钟下。
  when (led_count >= clock_freq.U) {  // 数满一秒的周期数（>= clock_freq）就清零重来。
    led_count := 0.U  // 清零，开始下一秒计数。
  }.otherwise {  // 未数满则继续加一。
    led_count := led_count + 1.U  // 每顶层时钟周期加 1，50 MHz 下数满 50_000_000 约为 1 秒（>= 判断带来 1 拍量级误差，可忽略）。
  }
  io.led := (led_count >= (clock_freq.U >> 1))  // 计数过半（>= clock_freq>>1，即半秒）LED 亮，前半秒灭：约 0.5 秒亮、0.5 秒灭。



}

// ---- Verilog 生成入口：运行此对象生成 verilog/z710v1.3/Top.v，再进 Vivado 工程上板 ----
object VerilogGenerator extends App {  // Scala 应用入口对象，运行它生成 Verilog。
  (new ChiselStage).execute(  // 调用 Chisel 生成器展开 Top。
    Array("-X", "verilog", "-td", "verilog/z710v1.3"),  // -X verilog 输出 Verilog，-td 指定输出目录 verilog/z710v1.3。
    Seq(ChiselGeneratorAnnotation(() => new Top("say_goodbye.asmbin")))   // program to run on CPU  // 生成对象是 Top，程序文件写死 say_goodbye.asmbin（注释原文：要在 CPU 上运行的程序）；换程序改这里或构造参数。
  )
}
