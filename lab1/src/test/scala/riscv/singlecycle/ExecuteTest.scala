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

// 测试 Execute（执行，含 ALU/ALUControl）：随机验 add，及 beq 相等跳/不等不跳与目标地址。
// poke 直接驱动指令与操作数，expect 查 ALU 结果、跳转标志/地址。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.{ALUOp1Source, ALUOp2Source, Execute, InstructionTypes}

class ExecuteTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "Execute of Single Cycle CPU"
  it should "execute correctly" in {
    test(new Execute).withAnnotations(TestAnnotations.annos) { c =>

      // 第一段：add x3, x2, x1（0x001101b3），随机操作数跑 101 轮
      c.io.instruction.poke(0x001101b3L.U)
      // immediate/操作数来源不 poke，默认为 0（两操作数都取寄存器，正合 R 型）
      //c.io.immediate.poke(0.U)
      //c.io.aluop1_source.poke(0.U)
      //c.io.aluop2_source.poke(0.U)

      var x = 0
      for (x <- 0 to 100) {
        val op1 = scala.util.Random.nextInt(429496729)
        val op2 = scala.util.Random.nextInt(429496729)
        val result = op1 + op2
        val addr = scala.util.Random.nextInt(32)

        c.io.reg1_data.poke(op1.U)
        c.io.reg2_data.poke(op2.U)

        c.clock.step()
        c.io.mem_alu_result.expect(result.U)
        c.io.if_jump_flag.expect(0.U) // add 不跳转
      }

      // 第二段：beq x1, x2, 2（0x00208163）；目标 = PC(2) + 立即数(2) = 4，操作数来源选 PC/立即数
      c.io.instruction.poke(0x00208163L.U)
      c.io.instruction_address.poke(2.U)
      c.io.immediate.poke(2.U)
      c.io.aluop1_source.poke(1.U)
      c.io.aluop2_source.poke(1.U)
      c.clock.step()

      // 相等（9, 9）：应跳转到 4
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(9.U)
      c.clock.step()
      c.io.if_jump_flag.expect(1.U)
      c.io.if_jump_address.expect(4.U)

      // 不等（9, 19）：不跳转
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(19.U)
      c.clock.step()
      c.io.if_jump_flag.expect(0.U)
      c.io.if_jump_address.expect(4.U) // 目标地址无条件算出，flag 只决定用不用
    }
  }
}
