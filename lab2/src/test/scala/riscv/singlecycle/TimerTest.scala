// Copyright 2022 hrpccs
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
TimerTest 只检查 MMIO 写 limit（偏移 0x4）和写 0 关 enabled（偏移 0x8），不检查 signal_interrupt。
*/
// 策略：把 Timer 当 MMIO 设备直接 poke 总线信号，写后从调试口读回核对。
// 【验收重点】本测试只验两件事：偏移 0x4 写 limit、偏移 0x8 写 0 关 enabled。
// 它不验 signal_interrupt 波形、不验 count 计数/清零、不验 MMIO 读数据口——问到要如实说。
// 中断是否按时拉高，靠整机 SimpleTrapTest 间接覆盖，不靠本文件。
package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.{Parameters, TestAnnotations}
import peripheral.{RAMBundle, Timer}

class TimerTest extends AnyFlatSpec with ChiselScalatestTester {

  // 包装Timer使测试直接访问RAMBundle和调试端口。
  // 为何要包装：Timer 的 bundle.write_strobe 是 Vec[Bool]，测试台把它转成 4 位 UInt 方便 poke。
  // debug_limit/debug_enabled 是测试专用观察口，直接透传内部寄存器，不走 MMIO 读通路。
  // 注意包装层没有引出 signal_interrupt——这正是本测试测不到中断信号的结构原因。
  class TestTimer extends Module {
    val io = IO(new Bundle {
      val debug_limit = Output(UInt(Parameters.DataWidth))
      val debug_enabled = Output(Bool())
      val bundle = new RAMBundle

      val write_strobe = Input(UInt(4.W))
      // write_strobe 每位对应一个字节通道；bundle 是与 RAM 共用的总线接口（地址/数据/使能）。
      // 调试口只出不进：测试只能观察 limit/enabled，不能靠它改内部状态。
    })
    val timer = Module(new Timer)
    // 调试口直连内部寄存器：写生效的下一拍即可 expect，不必再发 MMIO 读。
    // bundle 整束透传，唯独 write_strobe 单独转换：asBools 把 4 位拆成 4 个 Bool。
    io.debug_limit := timer.io.debug_limit
    io.debug_enabled := timer.io.debug_enabled

    timer.io.bundle <> io.bundle
    timer.io.bundle.write_strobe := VecInit(io.write_strobe.asBools)
  }

  // 写 limit 后读 debug_limit 核对，再写 0 关闭并核对 debug_enabled。
  // 刺激顺序：先写 limit=0x990315 并核对，再写 enabled=0 并核对关闭。
  // 期望：debug_limit 等于刚写入的值；debug_enabled 变为 false（初始默认为 true）。
  // 证明：MMIO 地址译码（0x4/0x8 分别选 limit/enabled）与寄存器写入通路正确。
  // 顺序有讲究：先写 limit 再关使能，避免关了之后分不清是没写进还是被禁用。
  behavior of "Timer"
  it should "read and write the limit" in {
    test(new TestTimer).withAnnotations(TestAnnotations.annos) {c =>
      // 四字节写掩码1111，允许写完整32位字。
      c.io.write_strobe.poke(0xF.U)
      // 0xF=1111 四字节全写；但当前 Timer 写通路其实不看 write_strobe，整字直接写入。
      // 【验收重点】所以本测试证明不了字节选通：换成 0x1 结果也一样，老师问到要承认。
      // write_enable 是真正的写开关：为 true 且时钟沿到来时，地址选中的寄存器才更新。
      c.io.bundle.write_enable.poke(true.B)
      // 向内部偏移0x4写limit，对应完整映射0x80000004。
      c.io.bundle.address.poke(0x4.U)
      // 完整 MMIO 地址是 0x80000004，模块内部只收到偏移 0x4（高位译码在内存/总线层完成）。
      // 0x990315 是任意醒目测试值：与默认 limit（100000000）不同，写没写进一眼可辨。
      // 写 limit 的副作用是 count 清零重新计数，但本测试没有观察 count，未验这一点。
      // step 一拍：limit 是寄存器，poke 后要等时钟沿才真正更新，沿前读仍是旧值。
      c.io.bundle.write_data.poke(0x990315.U) // 任意测试值，写什么应读回什么
      c.clock.step()
      c.io.bundle.write_enable.poke(false.B)
      // 写完立刻撤销使能，防止后续 step 时把同一数据重复写、或误写到新地址。
      // 再 step 一拍后 expect：给寄存器更新和调试口传播留足时间，读到的是稳定终态。
      c.clock.step()
      c.io.debug_limit.expect(0x990315.U)
      c.io.bundle.write_enable.poke(true.B)
      // 向内部偏移0x8写0关闭计时器，对应0x80000008。
      c.io.bundle.address.poke(0x8.U)
      // 完整地址 0x80000008 对应 enabled 寄存器；写 0 关闭、写非 0 打开（实现为 data =/= 0）。
      // 这里只测写 0 关闭，不测写 1 重新打开；enabled 初值 true，所以 false 必然是这次写的效果。
      // step 后撤销使能再 expect：debug_enabled 应为 false，证明地址 0x8 选中的确实是 enabled。
      // 关闭 enabled 只是禁止 signal_interrupt 发出，count 仍在计数——本测试对此无观察。
      c.io.bundle.write_data.poke(0.U)
      c.clock.step()
      c.io.bundle.write_enable.poke(false.B)
      c.io.debug_enabled.expect(false.B)
      // 总覆盖限制：未验 signal_interrupt 拉高时机（count 接近 limit 时）、未验读口 read_data、
      // 未验偏移 0x0 读 count、未验写 limit 清零 count、未验重新使能与部分字节写。
      // 老师若问“Timer 测全了吗”：没有，这里只测 MMIO 写配置两条通路，中断行为靠整机测试兜底。
    }
  }
}

