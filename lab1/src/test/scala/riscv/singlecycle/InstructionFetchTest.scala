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

// ============================================================================
// 测试对象：InstructionFetch（取指模块）
// 测试内容：PC（程序计数器）更新逻辑是否正确，只测地址、不测取到的指令内容。
//   情况 1（顺序执行）：下一拍 PC = 当前 PC + 4
//   情况 2（跳转）：下一拍 PC = 跳转目标地址
// 测试方法：随机跑 101 轮，每轮随机选“跳 / 不跳”中的一种，用 expect 检查
//           step 一拍后的 instruction_address 是否等于期望值。
// ============================================================================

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
      // 入口地址：程序从 0x1000 开始执行，与 ProgramCounter.EntryAddress 一致
      val entry = 0x1000
      // pre：上一拍的 PC 值；cur：本拍期望的 PC 值（每轮开始前更新）
      var pre = entry
      var cur = pre
      // 全程指令有效：instruction_valid 为真时 PC 才会更新
      c.io.instruction_valid.poke(true.B)
      var x = 0
      // 随机测试 101 轮，每轮随机决定跳或不跳
      for (x <- 0 to 100) {
        Random.nextInt(2) match {
          case 0 => // 不跳转：下一拍 PC 应为上一拍 PC + 4（RV32I 定长 32 位指令）
            cur = pre + 4
            c.io.jump_flag_id.poke(false.B)
            c.clock.step()
            c.io.instruction_address.expect(cur)
            pre = pre + 4
          case 1 => // 跳转：把跳转目标地址固定 poke 为入口地址，下一拍 PC 应回到 0x1000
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
