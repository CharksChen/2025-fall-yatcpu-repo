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

// 测试 RegisterFile（32 个通用寄存器）：写后读、x0 恒 0、同步写/异步读时序。
// poke 驱动写使能/地址/数据，step 推时钟沿，expect 查读出值；timescope 限定 poke 的生效范围。
// 策略：三个独立 it 用例分别验写后读、x0 恒零、读写时序；每个用例新建 RegisterFile，互不干扰。
// 刺激：poke 写使能/写地址/写数据；期望：从读口 expect 读出值。
// 【验收重点】寄存器堆是同步写、异步读：写要等时钟沿，读给地址立刻出数据。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.RegisterFile

// 读口有两个（read_address1/2），本文件只用读口1；双口同时读不同寄存器未覆盖。
class RegisterFileTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Register File of Single Cycle CPU"
  // 用例 1：写后读——往 x1 写 0xDEADBEEF，时钟沿后应读回同一值
  // 刺激：timescope 内使能写、地址 x1、数据 0xDEADBEEF，step 一拍完成写入。
  // 期望：timescope 结束后（写使能自动撤销）读 x1 得同一值，证明数据真正存进去了。
  // 选 0xDEADBEEF 是因为位模式醒目、高低字节都非零，写错位/截断一眼能看出来。
  // timescope 的作用：块内 poke 在块结束时恢复原值，避免写使能一直开着误写后续读操作。
  it should "read the written content" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(1.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
      }
      // 此时已过时钟沿且写使能撤销；异步读：poke 地址后不 step 直接 expect。
      // 若读口是同步的，这里会读到旧值——能立刻读对正证明异步读。
      c.io.read_address1.poke(1.U)
      c.io.read_data1.expect(0xDEADBEEFL.U)
    }
  }

  // 用例 2：x0 恒为 0——往 x0 写任何值都被忽略，读出仍是 0
  // 刺激：同上但写地址换成 x0，数据仍是 0xDEADBEEF；期望读 x0 仍为 0。
  // 证明：x0 被硬件强制为零，写请求被忽略，这是 RISC-V 的硬性规定而非软件约定。
  // 【验收重点】实现上通常读 x0 时直接返回 0、或写入时屏蔽地址 0；本测试只验外部行为。
  // 限制：只验写后读 x0，未验“先写 x0 再读其它寄存器不受影响”。
  it should "x0 always be zero" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(0.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
      }
      // 与用例1只差写地址一个变量：x1 写得进、x0 写不进，对照隔离出 x0 特殊性。
      c.io.read_address1.poke(0.U)
      c.io.read_data1.expect(0.U)
    }
  }

  // 用例 3：读写时序——写在时钟沿才生效，读是异步的（给地址即出数据）
  // 刺激：先读 x2（应为初始 0），再发起写 x2=0xDEADBEEF，step 后再读。
  // 期望：写前 0、时钟沿后新值、timescope 结束后再读仍是新值（数据保持）。
  // 证明：写在时钟沿才生效（同步写），且写入后不依赖写使能保持。
  // 注意：本用例没有在 step 之前、poke 写信号之后立刻读，所以“沿前读旧值”只验了写前初始态。
  it should "read the writing content" in {
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c =>
      timescope {
        // 写之前读 x2，应为初始值 0
        c.io.read_address1.poke(2.U)
        c.io.read_data1.expect(0.U)
        c.io.write_enable.poke(true.B)
        c.io.write_address.poke(2.U)
        c.io.write_data.poke(0xDEADBEEFL.U)
        c.clock.step()
        // 时钟沿后读 x2，应为刚写入的新值
        // 已跨过时钟沿：异步读立刻看到新值，无需再等一拍。
        // 紧接着的 step 是让写使能再保持一拍，验证重复写同值不破坏数据。
        c.io.read_address1.poke(2.U)
        c.io.read_data1.expect(0xDEADBEEFL.U)
        c.clock.step()
      }
      // timescope 已结束、写信号撤销，x2 仍保持新值：证明存的是寄存器状态而非直通。
      c.io.read_address1.poke(2.U)
      c.io.read_data1.expect(0xDEADBEEFL.U)
    }
  }

}
