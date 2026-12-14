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

// 测试 InstructionFetch（取指）：只验 PC 更新，不验取到的指令内容。
// 随机 101 轮：不跳则下一拍 PC+4，跳则 PC=跳转目标；poke 驱动、step 推一拍、expect 查地址。
// 策略：随机在“顺序执行”和“跳转”之间二选一，跑 101 轮，逐步核对 PC 轨迹。
// 刺激只有 jump_flag/jump_address/instruction_valid 三个输入；指令内容不参与本模块测试。
// 【验收重点】PC 是寄存器：poke 跳转信号后要 step 一拍，instruction_address 才更新为新 PC。
// 未覆盖：valid=0 保持、任意跳转目标（只测回入口）、PC 溢出回绕、instruction 输出口。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.Parameters
import riscv.core.{ALUOp1Source, ALUOp2Source, InstructionFetch, InstructionTypes,ProgramCounter}


import scala.math.pow
import scala.util.Random



// 单个 it 用例；pre/cur 是 Scala 侧的“影子 PC”，用来独立算出每拍的期望地址。
// 随机种子未固定，每次跳/不跳序列不同，但期望值随序列现算，所以断言始终成立。
class InstructionFetchTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "InstructionFetch of Single Cycle CPU"
  it should "fetch instruction" in {
    test(new InstructionFetch).withAnnotations(TestAnnotations.annos) { c =>
      // 入口地址 0x1000
      val entry = 0x1000
      // 0x1000 与 Parameters.EntryAddress 对应，是复位后第一条指令的地址。
      // 跳转目标故意固定回入口：既验跳转生效，又避免 PC 跑到未定义区域。
      // pre=上一拍 PC，cur=本拍期望 PC
      var pre = entry
      var cur = pre
      // 指令有效时 PC 才更新
      c.io.instruction_valid.poke(true.B)
      // instruction_valid=1 表示当前指令有效、PC 可以更新；本测试全程保持为 1。
      // 限制：valid=0 时 PC 应保持不变的情形没有测，老师问到要如实说未覆盖。
      var x = 0
      // 每轮先在 Scala 里算期望，再 poke 硬件输入、step、expect，三步顺序不能乱。
      // 101 轮足够让跳与不跳多次交替，验证 PC 状态在两种模式间切换不丢步。
      for (x <- 0 to 100) {
        Random.nextInt(2) match {
          case 0 => // 不跳：PC+4（定长 32 位指令）
            // 不跳：期望 PC=pre+4；+4 是因为 RV32 指令定长 4 字节（本设计无压缩指令）。
            // jump_address 此时不 poke、保持旧值：flag=0 时它应被忽略，这正是要验的。
            // expect 后把 pre 同步为新 PC，供下一轮计算；影子 PC 与硬件 PC 必须始终一致。
            cur = pre + 4
            c.io.jump_flag_id.poke(false.B)
            c.clock.step()
            c.io.instruction_address.expect(cur)
            pre = pre + 4
          case 1 => // 跳：目标固定为入口地址，PC 回到 0x1000
            // 跳：flag=1 且目标=入口，step 后 PC 应直接变 0x1000，与之前走了多远无关。
            // 这模拟 jal/分支成立时取指模块改 PC 的动作；目标怎么算出来是 Execute 的事。
            // pre 重置为入口，下一轮不跳时将从 0x1004 继续，验证跳转后顺序执行恢复正常。
            c.io.jump_flag_id.poke(true.B)
            c.io.jump_address_id.poke(entry)
            c.clock.step()
            c.io.instruction_address.expect(entry)
            pre = entry
        }
      }

      }
    }
}
