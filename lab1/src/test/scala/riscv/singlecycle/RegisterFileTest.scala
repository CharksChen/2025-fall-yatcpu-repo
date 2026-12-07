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

// ============================================================================
// 测试对象：RegisterFile（寄存器堆，32 个 32 位通用寄存器）
// 测试内容：共 3 个小用例。
//   用例 1：写后读——写入的值能正确读回。
//   用例 2：x0 恒为 0——往 0 号寄存器写任何值都无效，读出永远是 0。
//   用例 3：读写时序——寄存器堆写是同步的（时钟沿才生效）、读是异步的
//           （组合逻辑，地址一给就出数据，不用等时钟沿）。
// 测试方法：poke 写使能 / 写地址 / 写数据，c.clock.step() 推进一步时钟，
//           再 poke 读地址、expect 读出的数据。timescope 块用于把写操作
//           的 poke 限制在该时间范围内，出了块信号恢复原值。
// ============================================================================

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.RegisterFile

class RegisterFileTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Register File of Single Cycle CPU"
  // 用例 1：写后读——往 x1 写 0xDEADBEEF，时钟沿后读 x1 应得到同一个值
  it should "read the written content" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(1.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
      }
      c.io.read_address1.poke(1.U)
      c.io.read_data1.expect(0xDEADBEEFL.U)
    }
  }

  // 用例 2：x0 恒为 0——往 x0 写 0xDEADBEEF，读 x0 仍应是 0
  // （RISC-V 规定 0 号寄存器硬连线为 0，硬件上写 x0 会被忽略）
  it should "x0 always be zero" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(0.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
      }
      c.io.read_address1.poke(0.U)
      c.io.read_data1.expect(0.U)
    }
  }

  // 用例 3：读写时序——同一周期内先读（旧值），写操作在时钟沿后才生效
  it should "read the writing content" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        // 还没写之前读 x2，期望是初始值 0
        c.io.read_address1.poke(2.U)
        c.io.read_data1.expect(0.U)
        // 发起写操作：往 x2 写 0xDEADBEEF（写在时钟沿才真正写入）
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(2.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
        // 时钟沿过后读 x2，应得到刚写入的新值（读是异步的，不用等时钟沿）
        c.io.read_address1.poke(2.U)
        c.io.read_data1.expect(0xDEADBEEFL.U)
        c.clock.step()
      }
      // 出了 timescope 块再读一次 x2，值应保持为 0xDEADBEEF
      c.io.read_address1.poke(2.U)
      c.io.read_data1.expect(0xDEADBEEFL.U)
    }
  }

}
