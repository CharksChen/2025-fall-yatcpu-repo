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
 * ================= 文件总览：UART 串口外设 =================
 * 角色：CPU 与外界（串口终端）之间逐字节收发数据的串行接口。
 *       一根线发（txd）、一根线收（rxd），空闲时线路保持高电平 1；
 *       发一帧 = 1 位起始位(0) + 8 位数据(低位先行) + 2 位停止位(1)，
 *       无校验位。收发各是一个小状态机，内部用 ready/valid 握手传字节。
 * 组成（自下而上）：Tx 发送状态机、Rx 接收状态机、Buffer 单字节缓冲、
 *       BufferedTx = Buffer + Tx、Uart = BufferedTx + Rx + MMIO 寄存器层。
 * 与 CPU 总线的连接：Uart.io.bundle 是 RAMBundle（定义在 Memory.scala），
 *       方向以“外设”为基准：address/write_data/write_enable/write_strobe
 *       是 Input（CPU 给外设），read_data 是 Output（外设回 CPU）。
 *       CPU 侧在 CPUBundle/MemoryAccess 里用 Flipped(new RAMBundle) 把
 *       方向整体翻转，所以两边用 <> 一接即可。顶层 Top.scala 用地址
 *       最高 3 位 deviceSelect 选设备（UART 是 2，即 0x4000_0000 段），
 *       再把 cpu.io.memory_bundle <> uart.io.bundle。
 * MMIO 寄存器（bundle.address 是段内偏移：CPU.scala 已把地址最高 3 位
 *       清零，软件写 0x40000010，这里看到的是 0x10）：
 *       0x04 只读：波特率常数 baudRate（软件可读回确认配置）；
 *       0x08 只写：写非 0 置位中断信号、写 0 清除（兼作中断开关）；
 *       0x0C 只读：最近收到的一个字节，读它同时清中断；
 *       0x10 只写：写入的低 8 位作为一个字节从 txd 发出。
 *       注意：没有状态寄存器，软件无法轮询“发送忙不忙/收到没有”，
 *       只能靠 signal_interrupt 中断，或按波特率自己延时。
 * 实例化参数：frequency = 模块工作时钟频率(Hz)，baudRate = 波特率；
 *       z710 顶层是 25MHz / 115200，z710v1.3 顶层是 50MHz / 115200。
 * 可能的验收问题：
 *   Q1 波特率怎么来的？A：计数器每数满 frequency/baudRate 个时钟
 *      推进一位，25MHz/115200 约 217 个时钟一位，实际约 115207 baud。
 *   Q2 为什么接收要等 1.5 位再采样？A：先跳过起始位，在每一位
 *      数据的正中间采样，抗时钟偏差能力最强。
 *   Q3 发送为什么要加 Buffer？A：Tx 只在一位结束的那个周期才
 *      ready，CPU 写寄存器的时刻对不上，Buffer 把字节先存住等 Tx。
 *   Q4 收到字节后 CPU 怎么知道？A：Rx 收满 8 位后 Uart 层把字节
 *      存入 rxData 并拉高 signal_interrupt，CPU 读 0x0C 取数清中断。
 */

package peripheral // 本文件属于 peripheral 包，与 Memory、显示等外设同包

import chisel3._ // Chisel 基础类型：Module、IO、Bundle、RegInit、when 等
import chisel3.util._ // 工具库：DecoupledIO、Cat（拼接）、Enum 等

// UartIO：一个字节宽的 ready/valid 握手通道。
// DecoupledIO(UInt(8.W)) 自带三根信号：
//   bits  (8 位，Output)：要传的字节；
//   valid (Bool，Output)：发送方说“我有数据”；
//   ready (Bool，Input) ：接收方说“我能收”。
// valid && ready 同周期为真 = 一次握手完成，字节在时钟沿被取走。
// 谁用 Flipped(new UartIO())，谁就是接收方（方向整体翻转）。
class UartIO extends DecoupledIO(UInt(8.W)) {
}


/**
 * Transmit part of the UART.
 * A minimal version without any additional buffering.
 * Use a ready/valid handshaking.
 * （发送状态机：无缓冲，靠 ready/valid 握手。核心是一个 11 位移位
 *  寄存器 shiftReg 装整帧，一个分频计数器 cntReg 定每位的持续时间，
 *  一个 bitsReg 数还剩几位没发。txd 永远等于 shiftReg 的最低位，
 *  所以只要定时把 shiftReg 右移，帧就一位一位从 txd 吐出去。）
 */
class Tx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val txd = Output(UInt(1.W)) // 串行发送线，1 位，接到芯片引脚
    val channel = Flipped(new UartIO()) // Flipped 后本模块是接收方：ready 变 Output、valid/bits 变 Input

  })

  // 每位持续的时钟周期数减 1。公式 ((f + baud/2) / baud - 1) 是
  // 四舍五入的整数除法：先加半个除数再整除，得到最接近的整数比，
  // 再减 1 是因为计数器从 BIT_CNT 数到 0 共 BIT_CNT+1 个周期。
  // 例：25MHz/115200 -> (25000000+57600)/115200-1 = 217-1 = 216，
  // 即每位 217 个时钟，实际波特率 25000000/217 约 115207，误差极小。
  // 这是 Scala 整数在生成硬件时算好的常数，不是硬件除法器。
  val BIT_CNT = ((frequency + baudRate / 2) / baudRate - 1).U

  // 发送移位寄存器。RegInit(0x7ff.U) 复位值 0x7ff = 11 位全 1，
  // 位宽由初值推断为 11 位。全 1 意味着 txd 空闲时为高电平，
  // 符合 UART 空闲约定；帧长也正好 11 位（1 起始+8 数据+2 停止）。
  val shiftReg = RegInit(0x7ff.U)
  // 位定时计数器，20 位宽（足够装 50MHz/9600 这类大分频比），复位 0。
  val cntReg = RegInit(0.U(20.W))
  // 还剩多少位没移出，4 位宽（最大 11），复位 0 表示空闲。
  val bitsReg = RegInit(0.U(4.W))

  // 只有在“一位刚结束(cntReg==0)且没有剩余位(bitsReg==0)”的那个
  // 周期才 ready。注意空闲时 cntReg 也在循环计数，所以 ready 是
  // 每 217 个周期才出现一个周期的脉冲——这正是外面要加 Buffer 的
  // 原因：上游必须把 valid 一直保持到这个脉冲到来。
  io.channel.ready := (cntReg === 0.U) && (bitsReg === 0.U)
  // txd 组合输出 shiftReg 最低位：当前要发的那一位就坐在 bit0。
  io.txd := shiftReg(0)

  when(cntReg === 0.U) { // 一位的时间到（或刚复位）：推进状态机

    cntReg := BIT_CNT // 重新装载分频计数，开始计下一位的时间
    when(bitsReg =/= 0.U) { // 帧还没发完：右移一位
      val shift = shiftReg >> 1 // 逻辑右移，最高位补 0，得到 10 位结果（组合逻辑，非寄存器）
      // 把移位结果放回 shiftReg，最高位手动补 1：帧发完后寄存器
      // 自然变回全 1，txd 回到空闲高电平，不需要额外处理。
      // Cat(a,b) 是位拼接，a 在高位；这里 Cat(1.U, shift(9,0)) 共 11 位。
      shiftReg := Cat(1.U, shift(9, 0))
      bitsReg := bitsReg - 1.U // 剩余位数减 1
    }.otherwise { // bitsReg==0：空闲，可以装载新帧
      when(io.channel.valid) { // 上游有字节要发（且本周期 ready 为真，握手成立）
        // 拼帧：Cat(Cat(3.U, bits), 0.U)。3.U 是 2 位的 2'b11（两个
        // 停止位，在最高位），中间 8 位数据，0.U 是 1 位起始位（最低位）。
        // 因为从 bit0 先出，所以线上顺序是：起始位0、数据bit0..bit7、
        // 停止位1、停止位1，低位先行，符合 UART 规范。
        shiftReg := Cat(Cat(3.U, io.channel.bits), 0.U) // two stop bits, data, one start bit（两停止位、数据、一位起始位）
        bitsReg := 11.U // 整帧 11 位，接下来要移 11 次才发完
      }.otherwise { // 没人要发：保持全 1，txd 维持空闲高电平
        shiftReg := 0x7ff.U
      }
    }

  }.otherwise { // cntReg 还没数到 0：这一位还没到时间，只递减计数
    cntReg := cntReg - 1.U
  }
  // Chisel 语义提醒：寄存器在 when 分支里没被赋值时保持原值，
  // 上面每个寄存器在每条路径上要么被赋值、要么保持，不会生成锁存器。
}

/**
 * Receive part of the UART.
 * A minimal version without any additional buffering.
 * Use a ready/valid handshaking.
 *
 * The following code is inspired by Tommy's receive code at:
 * https://github.com/tommythorn/yarvi
 * （接收状态机：无缓冲，ready/valid 握手。思路是检测起始位的下降沿，
 *  先等 1.5 位时间跳过起始位、落到第 0 位数据的正中间，然后每隔
 *  1 位时间采样一次，共采 8 次拼回一个字节。采样点在位中间，
 *  对收发双方时钟频率的小偏差最不敏感。）
 */
class Rx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val rxd = Input(UInt(1.W)) // 串行接收线，1 位，来自芯片引脚，异步于本模块时钟
    val channel = new UartIO() // 不翻转：本模块是发送方，valid/bits 是 Output、ready 是 Input

  })

  // 与 Tx 相同：每位周期数减 1（25MHz/115200 时为 216，每位 217 周期）。
  val BIT_CNT = ((frequency + baudRate / 2) / baudRate - 1).U
  // 1.5 位的周期数减 1：(3*f/2 + baud/2)/baud - 1，四舍五入同上。
  // 例：25MHz/115200 -> 37557600/115200-1 = 326-1 = 325，
  // 即等 326 个周期，约 1.5 乘 217。用途：从检测到起始位开始，
  // 等 1.5 位后正好落在第 0 位数据的中间，开始第一次采样。
  val START_CNT = ((3 * frequency / 2 + baudRate / 2) / baudRate - 1).U

  // Sync in the asynchronous RX data, reset to 1 to not start reading after a reset
  // （两级同步器：rxd 是异步输入，直接用可能亚稳态。RegNext(x, 1.U)
  //  是带复位值 1 的一级寄存器，串两级把亚稳态概率压到可忽略；
  //  复位值取 1（空闲电平），避免复位后误以为来了起始位。
  //  代价是 rxReg 比真实 rxd 晚 2 个时钟，对 217 周期一位可忽略。）
  val rxReg = RegNext(RegNext(io.rxd, 1.U), 1.U)

  val shiftReg = RegInit(0.U(8.W)) // 接收移位寄存器，8 位，逐位拼出收到的字节
  val cntReg = RegInit(0.U(20.W)) // 位定时计数器，20 位，复位 0
  val bitsReg = RegInit(0.U(4.W)) // 还剩几位没采，4 位，复位 0 表示在等起始位
  val valReg = RegInit(false.B) // “已收满一个字节、等上游取走”的标志，复位假

  when(cntReg =/= 0.U) { // 正在等某一位的时间到：只递减计数
    cntReg := cntReg - 1.U
  }.elsewhen(bitsReg =/= 0.U) { // 计数到 0 且还有位要采：此刻是采样点
    cntReg := BIT_CNT // 装载下一位的定时（再等一整位）
    // 采样并移入：新采到的位放最高位，原有位整体右移。
    // 因为数据低位先行，最先采到的 bit0 会被后续 7 次移位
    // 一步步推到 bit0 的位置，采满 8 次后 shiftReg 正好是原字节。
    // Cat(rxReg, shiftReg>>1)：1 位加 7 位共 8 位。
    shiftReg := Cat(rxReg, shiftReg >> 1)
    bitsReg := bitsReg - 1.U // 待采位数减 1
    // the last shifted in（采的是最后一位时）
    when(bitsReg === 1.U) { // bitsReg 旧值是 1 说明这次采的是第 7 位（最后一位）
      valReg := true.B // 置“字节就绪”标志，下一周期 valid 拉高
    }
  }.elsewhen(rxReg === 0.U) { // wait 1.5 bits after falling edge of start（空闲且线路变低 = 起始位来了）
    cntReg := START_CNT // 先等 1.5 位，跳过起始位并对齐到数据位中间
    bitsReg := 8.U // 接下来要采 8 位数据
    // 注意：这里不校验停止位、也没有奇偶校验，采满 8 位就算收完；
    // 之后回到等起始位状态，停止位期间 rxReg=1 不会误触发。
  }
  // 三个分支互斥且按优先级排列：计数中、采样、等起始位。
  // 都不满足（空闲且 rxReg=1）时所有寄存器保持原值。

  when(valReg && io.channel.ready) { // 上游在 valid 为真时给了 ready，握手完成
    valReg := false.B // 清就绪标志，valid 随之拉低
  }
  // Chisel 的 := 是“后赋值覆盖先赋值”：若新字节收满的同一周期
  // 上游正好取走旧字节，这里的 false 会覆盖上面的 true，
  // 新字节的 valid 会丢（极端边界情况，Uart 层立即取数时基本不发生）。

  io.channel.bits := shiftReg // 收到的字节直接组合输出
  io.channel.valid := valReg // valid 就是就绪标志本身
  // 若上游迟迟不取（ready 一直为假），下一个字节收满会直接
  // 覆盖 shiftReg——单字节、无 FIFO，慢了就丢数，靠上层及时取走。
}

/**
 * A single byte buffer with a ready/valid interface
 * （单字节缓冲：解决 Tx 的 ready 只是周期性脉冲、上游写寄存器的
 *  时刻对不上的问题。上游随时把字节放进来存着，Buffer 保持
 *  valid 直到 Tx 的 ready 脉冲到来完成握手。）
 */
class Buffer extends Module {
  val io = IO(new Bundle {
    val in = Flipped(new UartIO()) // 输入侧：本模块是接收方（ready 输出、valid/bits 输入）
    val out = new UartIO() // 输出侧：本模块是发送方（valid/bits 输出、ready 输入）

  })

  // Enum(2) 生成两个状态编码，empty/full 是 Scala 模式解构出的
  // 两个常量。状态机只有“空”和“满”两个状态。
  val empty :: full :: Nil = Enum(2)
  val stateReg = RegInit(empty) // 状态寄存器，复位为空
  val dataReg = RegInit(0.U(8.W)) // 存字节的寄存器，8 位，复位 0

  io.in.ready := stateReg === empty // 空着才能收新字节
  io.out.valid := stateReg === full // 满着才有数据给下游
  // 注意 ready/valid 都只由状态决定，是 Moore 型输出，不组合依赖对方信号。

  when(stateReg === empty) { // 当前为空
    when(io.in.valid) { // 上游有数据（此时 in.ready 为真，握手成立）
      dataReg := io.in.bits // 把字节存下来
      stateReg := full // 转满，下一周期 out.valid 拉高
    }
  }.otherwise { // full（满）
    when(io.out.ready) { // 下游取走了（此时 out.valid 为真，握手成立）
      stateReg := empty // 转空，可以再收下一个
    }
  }
  // 满状态下即使上游 valid 也收不进来（in.ready 为假），
  // 同一周期不能“出一个进一个”，吞吐上限一字节，但对串口足够。
  io.out.bits := dataReg // 输出恒为存着的字节，valid 为假时下游忽略即可
}

/**
 * A transmitter with a single buffer.
 * （带单字节缓冲的发送器：Buffer 在前、Tx 在后串联。
 *  CPU 写一个字节进 Buffer 就能走人，Buffer 等 Tx 空闲时喂给它；
 *  若 Buffer 里已有字节未发、CPU 又写新字节，新字节会被丢弃
 *  （见 Uart 层对 ready 的处理），软件需按波特率控制发送间隔。）
 */
class BufferedTx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val txd = Output(UInt(1.W)) // 串行发送线，透传 Tx 的 txd
    val channel = Flipped(new UartIO()) // 字节输入通道，本模块是接收方

  })
  val tx = Module(new Tx(frequency, baudRate)) // 实例化发送状态机，透传频率/波特率参数
  val buf = Module(new Buffer) // 实例化单字节缓冲

  buf.io.in <> io.channel // <> 是 Bundle 整体连接：valid/bits 进 Buffer，ready 回上游，方向自动对齐
  tx.io.channel <> buf.io.out // Buffer 的输出接 Tx 的输入：valid/bits 进 Tx，ready 回 Buffer
  io.txd <> tx.io.txd // 单根信号也可用 <>，等价于 io.txd := tx.io.txd
}

// Uart：顶层外设模块，把收发状态机接到 CPU 的 MMIO 总线上。
// 对外三组信号：bundle（CPU 总线）、rxd/txd（串口引脚）、
// signal_interrupt（给 CPU 的中断请求，高电平有效、保持到被清除）。
class Uart(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val bundle = new RAMBundle // CPU 总线接口（地址/写数据/写使能/字节选通入，读数据出）
    val rxd = Input(UInt(1.W)) // 串行接收引脚
    val txd = Output(UInt(1.W)) // 串行发送引脚

    val signal_interrupt = Output(Bool()) // 中断请求输出，Bool 型
  })
  val interrupt = RegInit(false.B) // 中断标志寄存器，复位假；直接驱动 signal_interrupt
  // 最近收到的字节。RegInit(0.U) 初值 1 位，但下面被赋 8 位的
  // rx.io.channel.bits，Chisel 位宽推断会把寄存器扩到 8 位。
  val rxData = RegInit(0.U)

  val tx = Module(new BufferedTx(frequency, baudRate)) // 发送通路（带缓冲）
  val rx = Module(new Rx(frequency, baudRate)) // 接收状态机（无缓冲，靠本层立即取走）

  // ---- 读寄存器（组合逻辑：地址一到，read_data 立刻是对应值）----
  io.bundle.read_data := 0.U // 默认读出 0，下面按地址覆盖（后赋值覆盖先赋值）
  when(io.bundle.address === 0x4.U) { // 读偏移 0x04
    io.bundle.read_data := baudRate.U // 返回波特率常数（如 115200），供软件确认配置
  }.elsewhen(io.bundle.address === 0xC.U) { // 读偏移 0x0C
    io.bundle.read_data := rxData // 返回最近收到的字节（8 位零扩展到 32 位总线）
    interrupt := false.B // 读数据顺带清中断：寄存器赋值，下一周期生效
    // 注意总线没有“读使能”信号，只要 address 停在 0x0C 上，
    // 每个周期都会清中断——靠 CPU 访存只停留有限周期，无实际危害。
  }

  // ---- 写寄存器 ----
  tx.io.channel.valid := false.B // 默认不给发送通路喂数据
  tx.io.channel.bits := 0.U // 默认数据 0（valid 为假时无意义，仅为满足完整赋值）
  when(io.bundle.write_enable) { // CPU 发起写操作时才译码写地址
    when(io.bundle.address === 0x8.U) { // 写偏移 0x08：中断控制
      interrupt := io.bundle.write_data =/= 0.U // 写非 0 置位中断、写 0 清除（软件可手动触发/清除）
    }.elsewhen(io.bundle.address === 0x10.U) { // 写偏移 0x10：发送数据
      tx.io.channel.valid := true.B // 本周期向 Buffer 提出发送请求
      tx.io.channel.bits := io.bundle.write_data // 取写数据低 8 位为待发字节（高位自动截断）
      // 这里没有看 tx.io.channel.ready：若 Buffer 已满（上一字节
      // 还没发出去），这次写会被静默丢弃，软件必须自己控制节奏。
    }
  }
  // 赋值优先级：本段的 interrupt 赋值在读段之后，若同周期既读 0x0C
  // 又写 0x08（实际不可能，地址只有一个），以写段为准；
  // 而下面接收段的赋值更靠后，优先级最高。

  io.txd := tx.io.txd // 发送引脚直连发送通路输出
  rx.io.rxd := io.rxd // 接收引脚直连接收状态机输入

  io.signal_interrupt := interrupt // 中断标志直接输出（电平型，保持到被清）
  rx.io.channel.ready := false.B // 默认不取接收数据
  when(rx.io.channel.valid) { // Rx 收满一个字节
    rx.io.channel.ready := true.B // 立即握手取走，Rx 的 valReg 下一周期清零
    rxData := rx.io.channel.bits // 把字节存入 rxData，等 CPU 来读 0x0C
    interrupt := true.B // 置中断通知 CPU；此赋值在最后，同周期优先级最高
    // 若 CPU 还没读走上一个字节就又来新字节，rxData 会被覆盖，
    // 旧字节丢失——单字节接收、无 FIFO，中断处理必须及时。
  }
}
