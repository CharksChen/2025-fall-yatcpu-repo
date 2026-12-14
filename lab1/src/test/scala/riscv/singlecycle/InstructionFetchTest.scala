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

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.Parameters
import riscv.core.{ALUOp1Source, ALUOp2Source, InstructionFetch, InstructionTypes,ProgramCounter}


import scala.math.pow
import scala.util.Random



class InstructionFetchTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "InstructionFetch of Single Cycle CPU"
  it should "fetch instruction" in {
    test(new InstructionFetch).withAnnotations(TestAnnotations.annos) { c =>
      // 入口地址 0x1000
      val entry = 0x1000
      // pre=上一拍 PC，cur=本拍期望 PC
      var pre = entry
      var cur = pre
      // 指令有效时 PC 才更新
      c.io.instruction_valid.poke(true.B)
      var x = 0
      for (x <- 0 to 100) {
        Random.nextInt(2) match {
          case 0 => // 不跳：PC+4（定长 32 位指令）
            cur = pre + 4
            c.io.jump_flag_id.poke(false.B)
            c.clock.step()
            c.io.instruction_address.expect(cur)
            pre = pre + 4
          case 1 => // 跳：目标固定为入口地址，PC 回到 0x1000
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
