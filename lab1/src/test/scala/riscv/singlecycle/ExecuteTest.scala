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
// 测试对象：Execute（执行模块，内含 ALU 与 ALUControl）
// 测试内容：分两段。
//   第一段：R 型 add 运算是否正确（随机数据，101 轮），以及 add 不应跳转。
//   第二段：beq 分支判断是否正确（相等跳、不等不跳），以及跳转地址的计算。
// 测试方法：用 poke 直接驱动 Execute 的输入端口（指令、寄存器数据、立即数、
//           操作数选择信号），用 expect 检查输出（ALU 结果、跳转标志、跳转地址）。
// ============================================================================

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

      // ---- 第一段：add 指令测试 ----
      // 指令 0x001101b3：add x3, x2, x1（x3 = x2 + x1）
      // 机器码拆解：opcode = 0110011（R 型），rd = 3，funct3 = 000，
      //            rs1 = 2，rs2 = 1，funct7 = 0000000（表示 add）
      c.io.instruction.poke(0x001101b3L.U) //x3 =  x2 + x1
      // 下面三行被注释掉了：immediate、aluop1_source、aluop2_source 不 poke，
      // 默认值就是 0，即两个操作数都选寄存器（ALUOp1Source.Register /
      // ALUOp2Source.Register），这正是 R 型 add 该走的通路，所以不用再 poke
      //c.io.immediate.poke(0.U)
      //c.io.aluop1_source.poke(0.U)
      //c.io.aluop2_source.poke(0.U)

      var x = 0
      // 随机跑 101 轮，每轮生成两个随机 32 位操作数
      for (x <- 0 to 100) {
        val op1 = scala.util.Random.nextInt(429496729)
        val op2 = scala.util.Random.nextInt(429496729)
        val result = op1 + op2
        // 下面这行生成的随机地址没有在测试里使用，不影响测试结果
        val addr = scala.util.Random.nextInt(32)

        // 把两个随机操作数送进 Execute 的寄存器数据输入端
        c.io.reg1_data.poke(op1.U)
        c.io.reg2_data.poke(op2.U)

        c.clock.step()
        // ALU 结果应等于两操作数之和（Scala 里算的期望值与硬件结果比对）
        c.io.mem_alu_result.expect(result.U)
        // add 不是跳转指令，跳转标志应为 0
        c.io.if_jump_flag.expect(0.U)
      }

      // ---- 第二段：beq 指令测试 ----
      // 指令 0x00208163：beq x1, x2, 2（若 x1 == x2 则跳到 PC + 2）
      // 机器码拆解：opcode = 1100011（B 型），funct3 = 000（beq），
      //            rs1 = 1，rs2 = 2，立即数 = 2
      c.io.instruction.poke(0x00208163L.U) //pc + 2 if x1 === x2
      // 当前指令地址 PC 固定为 2，跳转目标 = PC + 立即数 = 2 + 2 = 4
      c.io.instruction_address.poke(2.U)
      c.io.immediate.poke(2.U)
      // ALU 操作数 1 选指令地址（算目标地址 PC + 立即数），操作数 2 选立即数
      c.io.aluop1_source.poke(1.U)
      c.io.aluop2_source.poke(1.U)
      c.clock.step()

      // 情况 1：相等（x1 = 9，x2 = 9），应当跳转
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(9.U)
      c.clock.step()//add
      c.io.if_jump_flag.expect(1.U)
      c.io.if_jump_address.expect(4.U)

      // 情况 2：不等（x1 = 9，x2 = 19），不应当跳转
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(19.U)
      c.clock.step()
      c.io.if_jump_flag.expect(0.U)
      // 注意：跳转地址仍然是 4——跳转地址是无条件算出来的，
      // if_jump_flag 只决定“用不用这个地址”，不影响地址本身的计算
      c.io.if_jump_address.expect(4.U)
    }
  }
}
