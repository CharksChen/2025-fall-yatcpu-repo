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

package peripheral

import chisel3._
import chisel3.util._

// UART 的 MMIO 顶层：bundle 是从口，地址为设备内偏移（基址译码在总线上层完成）。
// 寄存器：+0x4 读波特率、+0x8 写中断标志、+0xC 读接收字节（读后清中断）、+0x10 写发送字节。
// 收到一字节时存入 rxData 并拉高 signal_interrupt，CPU 读 +0xC 后清除；
// write_strobe 在本设备被忽略，写事务按整字处理，只取 write_data 低 8 位发送。
// 串口内部的字节通道：DecoupledIO 即 ready/valid 握手 + 8 位数据，
// valid 与 ready 同拍为真时一字节完成交接；Tx/Rx/Buffer 之间都用它连接。
class UartIO extends DecoupledIO(UInt(8.W)) {
}


// UART 发送：无缓冲，ready/valid 握手收一字节后逐位移出（低位先出）。
// 发送器（无缓冲）：空闲时 ready 为高，收下一字节后按帧格式逐位移出到 txd。
// 帧格式：1 起始位(0) + 8 数据位（低位先出）+ 2 停止位(1)，共 11 位，无校验。
// frequency 是系统时钟 Hz、baudRate 是波特率，每比特持续 frequency/baudRate 个时钟。
// 上层 BufferedTx 在它前面加一字节缓冲，CPU 写完即可返回。
class Tx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val txd = Output(UInt(1.W))
    val channel = Flipped(new UartIO())

  })

  val BIT_CNT = ((frequency + baudRate / 2) / baudRate - 1).U // 每比特占的时钟数-1（frequency/baudRate 四舍五入）

  // shiftReg 是 11 位移位寄存器，txd 取其最低位；cntReg 是比特周期计数器，
  // bitsReg 是本帧剩余位数。复位时 shiftReg 全 1，txd 保持空闲高电平。
  val shiftReg = RegInit(0x7ff.U) // 11 位全 1：空闲时 txd 保持高电平
  val cntReg = RegInit(0.U(20.W))
  val bitsReg = RegInit(0.U(4.W))

  // 只有比特计数归零且无位待发时才接收新字节，ready 因此每帧只在帧间短暂拉高，
  // 发送期间上层必须保持 valid 等待（BufferedTx 的缓冲正是为此）。
  io.channel.ready := (cntReg === 0.U) && (bitsReg === 0.U)
  io.txd := shiftReg(0)

  // 状态机以 cntReg 归零为节拍：每归零一次就推进一位并重装 BIT_CNT；
  // 还有位待发则右移一位、高位补 1（移完后自然回到全 1 空闲态）；
  // 无位待发且有新字节则装载新帧（起始位 0 在最低位，下拍起 txd 拉低）；否则保持全 1。
  when(cntReg === 0.U) {

    cntReg := BIT_CNT
    when(bitsReg =/= 0.U) {
      val shift = shiftReg >> 1
      shiftReg := Cat(1.U, shift(9, 0))
      bitsReg := bitsReg - 1.U
    }.otherwise {
      when(io.channel.valid) {
        shiftReg := Cat(Cat(3.U, io.channel.bits), 0.U) // 帧格式：2 停止位 + 8 数据位 + 1 起始位(0)，低位先出
        bitsReg := 11.U
      }.otherwise {
        shiftReg := 0x7ff.U
      }
    }

  }.otherwise {
    cntReg := cntReg - 1.U
  }
}

// UART 接收：无缓冲，检出起始位后在每比特中间采样，收满一字节拉高 valid。
// 接收思路参考 Tommy Thorn 的 yarvi：https://github.com/tommythorn/yarvi
// 接收器（无缓冲）：监测 rxd 下降沿（起始位），在每个数据位中央采样，
// 收满 8 位后拉高 valid 等上层取走。不校验停止位、无帧错误检测，是极简实现。
// 采样时刻靠计数器对齐：检出起始位后等 1.5 个比特落到首个数据位中央，
// 之后每 1 个比特采一位，避开位边沿的电平跳变区。
class Rx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val rxd = Input(UInt(1.W))
    val channel = new UartIO()

  })

  val BIT_CNT = ((frequency + baudRate / 2) / baudRate - 1).U // 每比特占的时钟数-1（frequency/baudRate 四舍五入）
  val START_CNT = ((3 * frequency / 2 + baudRate / 2) / baudRate - 1).U // 等 1.5 比特，落到首个数据位中间采样

  // 异步 rxd 两级同步打拍，复位为 1 避免误判起始位
  val rxReg = RegNext(RegNext(io.rxd, 1.U), 1.U)

  // shiftReg 收集采样位，cntReg 是采样间隔计数器，bitsReg 是待采位数，
  // valReg 锁存接收完成标志，直到上层 ready 取走才清。
  val shiftReg = RegInit(0.U(8.W))
  val cntReg = RegInit(0.U(20.W))
  val bitsReg = RegInit(0.U(4.W))
  val valReg = RegInit(false.B)

  // 优先级：计数未归零先倒计时；归零且还有位待采则采样一位并重装 BIT_CNT，
  // 新位从最高位移入（低位先行，先收到的位最终落到 bit0）；
  // 空闲且 rxd 为低即检出起始位，装 START_CNT 开始一帧接收。
  when(cntReg =/= 0.U) {
    cntReg := cntReg - 1.U
  }.elsewhen(bitsReg =/= 0.U) {
    cntReg := BIT_CNT
    shiftReg := Cat(rxReg, shiftReg >> 1)
    bitsReg := bitsReg - 1.U
    // 最后一个数据位移入，接收完成
    when(bitsReg === 1.U) {
      valReg := true.B
    }
  }.elsewhen(rxReg === 0.U) { // 检出起始位（低电平），开始计时采样
    cntReg := START_CNT
    bitsReg := 8.U
  }

  // valid 保持到上层 ready 取走为止；若上层迟迟不取，下一帧会覆写 shiftReg 丢字节，
  // 本设计靠 Uart 顶层收到即取走存入 rxData 来避免。
  when(valReg && io.channel.ready) {
    valReg := false.B
  }

  io.channel.bits := shiftReg
  io.channel.valid := valReg
}

// 单字节缓冲：empty/full 两状态，隔离两侧的 ready/valid 时序。
// 单字节弹性缓冲：empty 时可接收、full 时可送出，把两侧 ready/valid 时序解耦，
// 使 CPU 写发送字节时不必等 Tx 空闲，写完立即返回（缓冲满时写会被丢弃，见 Uart）。
class Buffer extends Module {
  val io = IO(new Bundle {
    val in = Flipped(new UartIO())
    val out = new UartIO()
  })

  val empty :: full :: Nil = Enum(2)
  val stateReg = RegInit(empty)
  val dataReg = RegInit(0.U(8.W))

  io.in.ready := stateReg === empty
  io.out.valid := stateReg === full

  when(stateReg === empty) {
    when(io.in.valid) {
      dataReg := io.in.bits
      stateReg := full
    }
  }.otherwise { // full
    when(io.out.ready) {
      stateReg := empty
    }
  }
  io.out.bits := dataReg
}

// 带单字节缓冲的发送器：CPU 写一字节即可返回，不必等整帧发完。
// Buffer + Tx 串联：channel 先进缓冲，Tx 空闲时自动取走发送，
// 对外仍是 ready/valid 接口，ready 表示缓冲有空位。
class BufferedTx(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val txd = Output(UInt(1.W))
    val channel = Flipped(new UartIO())

  })
  val tx = Module(new Tx(frequency, baudRate))
  val buf = Module(new Buffer)

  buf.io.in <> io.channel
  tx.io.channel <> buf.io.out
  io.txd <> tx.io.txd
}

// UART 的 MMIO 接口（地址为从设备内偏移，板上波特率 115200）：
// 读 +0x4 得波特率，读 +0xC 取接收字节并清中断；
// 写 +0x8 非零置中断标志，写 +0x10 发送一字节。收到字节时拉高 signal_interrupt。
class Uart(frequency: Int, baudRate: Int) extends Module {
  val io = IO(new Bundle {
    val bundle = new RAMBundle
    val rxd = Input(UInt(1.W))
    val txd = Output(UInt(1.W))

    val signal_interrupt = Output(Bool())
  })
  val interrupt = RegInit(false.B)
  val rxData = RegInit(0.U)

  val tx = Module(new BufferedTx(frequency, baudRate))
  val rx = Module(new Rx(frequency, baudRate))

  // 读译码：默认返回 0，只对 +0x4/+0xC 两个偏移给出数据；
  // 读 +0xC 有副作用——同拍清中断标志，软件读一次即完成应答。
  io.bundle.read_data := 0.U
  when(io.bundle.address === 0x4.U) {
    io.bundle.read_data := baudRate.U
  }.elsewhen(io.bundle.address === 0xC.U) {
    io.bundle.read_data := rxData
    interrupt := false.B
  }

  // 写译码：先把发送通道 valid 拉低作默认值，写 +0x10 时才拉高一拍把字节送进缓冲；
  // 这里不检查缓冲是否已满，连写过快时后写字节可能被丢弃，软件需控制发送节奏。
  tx.io.channel.valid := false.B
  tx.io.channel.bits := 0.U
  when(io.bundle.write_enable) {
    when(io.bundle.address === 0x8.U) {
      interrupt := io.bundle.write_data =/= 0.U
    }.elsewhen(io.bundle.address === 0x10.U) {
      tx.io.channel.valid := true.B
      tx.io.channel.bits := io.bundle.write_data
    }
  }

  io.txd := tx.io.txd
  rx.io.rxd := io.rxd

  io.signal_interrupt := interrupt
  rx.io.channel.ready := false.B
  // 收到一字节：存入 rxData 并触发中断，等 CPU 读 +0xC 清除
  // 接收通路：Rx 一有完整字节就立即取走（ready 拉高）存入 rxData 并置中断，
  // 避免字节滞留在 Rx 里被下一帧覆写；新字节到来会覆写未读的 rxData。
  when(rx.io.channel.valid) {
    rx.io.channel.ready := true.B
    rxData := rx.io.channel.bits
    interrupt := true.B
  }
}
