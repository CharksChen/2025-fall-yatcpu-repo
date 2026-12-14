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
*/
package peripheral

import chisel3._
import chisel3.util._
import riscv.Parameters

class Timer extends Module {
  val io = IO(new Bundle {
    val bundle = new RAMBundle
    val signal_interrupt = Output(Bool())

    // 测试专用观察口，和普通 MMIO 读口不同。
    val debug_limit = Output(UInt(Parameters.DataWidth))
    val debug_enabled = Output(Bool())
  })

  // 三个寄存器：count 计数、limit 阈值、enabled 是否允许中断（上电默认开启）。
  val count = RegInit(0.U(32.W))
  val limit = RegInit(100000000.U(32.W))
  io.debug_limit := limit
  val enabled = RegInit(true.B)
  io.debug_enabled := enabled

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
  
  when(count >= limit) {
    count := 0.U
  }.otherwise {
    count := count + 1.U
  }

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

  // 实际行为：enabled 且 count >= limit-10 就拉高中断，约提前 11 拍并保持到回绕，
  // 不是到 limit 才发一拍脉冲；limit<10 时阈值取 limit 本身，避免无符号下溢。
  val threshold = Mux(limit >= 10.U, limit - 10.U, limit)
  io.signal_interrupt := enabled && (count >= threshold)
}
