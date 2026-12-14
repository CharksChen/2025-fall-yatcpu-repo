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
MMIO 定时器：count 逐拍计数、到 limit 回绕；enabled 允许时向 CLINT 发中断请求。
完整地址 0x80000004/0x80000008 分别是 limit/enable，片选后模块只看到偏移 0x4/0x8。
bundle 复用 RAM 接口，signal_interrupt 只是请求信号，不直接改 PC。
接口：bundle 是复用 RAM 的访存口（地址/写使能/写数据/读数据），
signal_interrupt 是给 CLINT 的中断请求，debug 口供测试直接观察内部状态。
邻居：CPU 访存地址高位片选选中本设备后，低位偏移经 bundle.address 送入；
完整地址 0x80000000/0x80000004/0x80000008 分别对应 count/limit/enable，
其中高 3 位 100 是片选号，模块内部只看到偏移 0x0/0x4/0x8。
三个寄存器 count/limit/enabled 是全部状态；读是组合的，写与计数在时钟沿生效。
验收问：Timer 和 CLINT 谁决定进不进中断？
答：Timer 只提请求，CLINT 结合 mstatus.MIE 决定接纳与否并改道 PC。
*/
package peripheral

import chisel3._
import chisel3.util._
import riscv.Parameters

// 【重点】本模块是 lab2 学生填写部分：MMIO 读写、计数回绕、中断拉高。
// 设计思路是把定时器做成“内存里的三个寄存器”，软件用普通 load/store
// 访问它，不需要专用指令——这就是 MMIO（内存映射 I/O）的基本思想。
class Timer extends Module {
  // bundle 方向以从设备视角定义：address/write_enable/write_data 是输入，
  // read_data 是输出；CPU 侧用 Flipped 翻转后正好对接。
  val io = IO(new Bundle {
    val bundle = new RAMBundle
    val signal_interrupt = Output(Bool())

    // debug_limit/debug_enabled 把内部寄存器直引到端口，测试不必走 MMIO
    // 读口就能断言 limit/enabled 是否被正确写入，与功能通路无关。
    // 测试专用观察口，和普通 MMIO 读口不同。
    val debug_limit = Output(UInt(Parameters.DataWidth))
    val debug_enabled = Output(Bool())
  })

  // count 从 0 逐拍加一；limit 初值 100000000 决定中断周期（拍数）；
  // enabled 上电默认为真，即不配置也会周期性请求中断，软件可写 0 关闭。
  // 注意 enabled 只门控中断输出，不停计数：关中断期间 count 照常回绕。
  // 三个寄存器：count 计数、limit 阈值、enabled 是否允许中断（上电默认开启）。
  val count = RegInit(0.U(32.W))
  val limit = RegInit(100000000.U(32.W))
  io.debug_limit := limit
  val enabled = RegInit(true.B)
  io.debug_enabled := enabled

  // 实验留白：补全MMIO读写、按strobe写寄存器、计数器更新与中断脉冲。TimerTest验证0x4写limit和0x8写0关闭定时器。
  //lab2(CLINTCSR)
  // 【重点】读通路是纯组合 MuxLookup：地址偏移命中哪个寄存器就直出其现值，
  // 未命中的偏移读 0；没有读使能信号，地址对了数据就摆在 read_data 上，
  // CPU 是否采用由它自己的 load 逻辑决定。enabled 是 Bool，读出时扩展为 0/1。
  // 老师可能问：读 count 会清零吗？答：不会，读无副作用，清零只发生在
  // 写 limit 或计数回绕时。
  // 【重点】MMIO 读：偏移 0x0/0x4/0x8 分别读 count/limit/enabled，组合逻辑直出。
  io.bundle.read_data := MuxLookup(
    io.bundle.address,
    0.U,
    IndexedSeq(
      0x0.U -> count,
      0x4.U -> limit,
      0x8.U -> enabled.asUInt
    )
  )
  
  // 【重点】计数与回绕：count 到达 limit 就清零重来，否则加一，
  // 于是中断请求以约 limit 拍为周期反复出现；用 >= 而非 == 是为了
  // limit 被软件改小到当前 count 以下时也能立刻回绕，不会计数跑飞。
  // 这段与下面的 MMIO 写同拍冲突时，写通路在代码顺序上靠后、优先级更高：
  // 写 limit 的那一拍 count 被清零，不会被这里的加一覆盖。
  when(count >= limit) {
    count := 0.U
  }.otherwise {
    count := count + 1.U
  }

  // 【重点】写通路只认 write_enable 与地址偏移：写 0x4 改 limit 并顺手
  // 清零 count，让新周期从写完这一拍重新计时，避免旧计数立刻触发中断；
  // 写 0x8 时数据非零开中断、为零关中断（只看是否为零，不挑具体值）；
  // 写 0x0（count）没有任何分支接，所以 count 对软件只读、改不了。
  // 写通路不看 write_strobe：sb/sh/sw 只要地址命中都整字写入，
  // 与 RAM 按字节掩码写不同，验收时要按代码实际行为答。
  // 老师可能问：怎么关掉定时器中断？答：向 0x80000008 写 0 关 enabled，
  // 或清 mstatus.MIE 在 CPU 侧屏蔽，两层开关任意一层关都能挡住。
  // 【重点】MMIO 写：写 limit 同时清零 count 重新计时；写 0x8 非零开启、写 0 关闭。
  // 写通路不看 write_strobe，整字写入（与 Memory 的按字节写不同）。
  when(io.bundle.write_enable) {
    when(io.bundle.address === 0x4.U) {
      limit := io.bundle.write_data
      count := 0.U
    }.elsewhen(io.bundle.address === 0x8.U) {
      enabled := io.bundle.write_data =/= 0.U
    }
  }

  // 【重点】中断拉高条件：enabled 且 count >= limit-10 就拉高，
  // 即提前约 11 拍开始请求并一直保持到 count 回绕，是电平信号不是一拍脉冲；
  // 这样即使 CPU 当拍关着 MIE，之后打开时请求还在，不会丢中断。
  // limit<10 时阈值取 limit 本身，防止 limit-10 无符号下溢成极大值
  // 导致永远等不到中断。请求被 CLINT 接纳后，软件应在处理程序里
  // 关 enabled 或改 limit，否则 mret 返回后会立刻再次陷入。
  // 实际行为：enabled 且 count >= limit-10 就拉高中断，约提前 11 拍并保持到回绕，
  // 不是到 limit 才发一拍脉冲；limit<10 时阈值取 limit 本身，避免无符号下溢。
  val threshold = Mux(limit >= 10.U, limit - 10.U, limit)
  io.signal_interrupt := enabled && (count >= threshold)
  //finish the read-write for count,limit,enabled. And produce appropriate signal_interrupt
}
