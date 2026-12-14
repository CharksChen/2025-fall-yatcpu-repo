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
// 策略：单模块激励——直接 poke 指令机器码和寄存器操作数，绕过取指/译码的真实来源。
// Execute 以组合逻辑为主：输入变、输出随之变；step 在这里主要推进仿真时间/对齐观察点。
// 覆盖面很窄：只测 add 与 beq 两条指令，其余 ALU 运算靠整机程序间接覆盖。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.{ALUOp1Source, ALUOp2Source, Execute, InstructionTypes}

// 只有一个 it 用例，内部先后两段：先随机 add，再定向 beq；两段共用同一个 Execute 实例。
// 因此第二段开始时要重新 poke 指令与来源选择，不能假设输入仍是第一段的值。
class ExecuteTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "Execute of Single Cycle CPU"
  it should "execute correctly" in {
    test(new Execute).withAnnotations(TestAnnotations.annos) { c =>

      // 第一段：add x3, x2, x1（0x001101b3），随机操作数跑 101 轮
      // 编码拆解：0x001101b3 = add x3, x2, x1（rs2=x1, rs1=x2, funct3=0, rd=x3, opcode=0110011）。
      // Execute 不写寄存器堆，所以 rd=x3 在这里不被检查，只查 mem_alu_result 与跳转标志。
      // 随机 101 轮是为了覆盖不同位模式的进位组合；期望值在 Scala 里用 op1+op2 现算。
      // 操作数上限约 4.29 亿（<2^29），两数和不溢出 32 位，避开了回绕/溢出边界——这是覆盖限制。
      c.io.instruction.poke(0x001101b3L.U)
      // immediate/操作数来源不 poke，默认为 0（两操作数都取寄存器，正合 R 型）
      //c.io.immediate.poke(0.U)
      //c.io.aluop1_source.poke(0.U)
      //c.io.aluop2_source.poke(0.U)

      var x = 0
      for (x <- 0 to 100) {
        val op1 = scala.util.Random.nextInt(429496729)
        val op2 = scala.util.Random.nextInt(429496729)
        // result 用 Scala Int 相加；因操作数受限不会溢出，可直接与硬件 32 位结果比。
        // 随机种子未固定：每跑一次数据不同，失败时要靠波形/日志复现当次输入。
        val result = op1 + op2
        val addr = scala.util.Random.nextInt(32)

        // addr 随机生成但从未使用，是遗留的无用变量；真正激励只有 op1/op2 两个操作数。
        // poke 后 step 一拍再 expect：给组合路径留稳定时间，也与其它用例的时序习惯一致。
        // 每轮都查 if_jump_flag=0，证明普通算术指令不会误触发跳转。
        c.io.reg1_data.poke(op1.U)
        c.io.reg2_data.poke(op2.U)

        c.clock.step()
        c.io.mem_alu_result.expect(result.U)
        c.io.if_jump_flag.expect(0.U) // add 不跳转
      }

      // 第二段：beq x1, x2, 2（0x00208163）；目标 = PC(2) + 立即数(2) = 4，操作数来源选 PC/立即数
      // 编码拆解：0x00208163 = beq x1, x2, +2；比较的是 reg1_data 与 reg2_data 是否相等。
      // aluop 来源都 poke 1：操作数1选 PC（instruction_address=2），操作数2选立即数（2），
      // 这样 ALU 算出的正是跳转目标 2+2=4；比较本身走 Execute 内部的相等判断，不看 ALU 结果。
      // 先 step 一拍让新指令/来源选择生效，再换操作数做相等/不等两组对照。
      c.io.instruction.poke(0x00208163L.U)
      c.io.instruction_address.poke(2.U)
      c.io.immediate.poke(2.U)
      c.io.aluop1_source.poke(1.U)
      c.io.aluop2_source.poke(1.U)
      // 来源编码 1 的含义由 ALUOp1Source/ALUOp2Source 枚举定义，这里直接 poke 裸数值。
      // 若来源选错，目标会变成寄存器值参与运算，expect(4) 立刻能暴露。
      c.clock.step()

      // 相等（9, 9）：应跳转到 4
      // 对照组一：9==9，条件成立，flag=1 且目标=4，取指模块将据此改 PC。
      // 只改操作数、不改指令，隔离出“比较结果”这一个变量。
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(9.U)
      c.clock.step()
      c.io.if_jump_flag.expect(1.U)
      c.io.if_jump_address.expect(4.U)

      // 不等（9, 19）：不跳转
      // 对照组二：9!=19，flag=0 表示顺序执行 PC+4；但目标地址仍被算出并保持 4。
      // 【验收重点】目标地址无条件计算、flag 决定是否采用，这是单周期数据通路的常见做法。
      c.io.reg1_data.poke(9.U)
      c.io.reg2_data.poke(19.U)
      c.clock.step()
      c.io.if_jump_flag.expect(0.U)
      c.io.if_jump_address.expect(4.U) // 目标地址无条件算出，flag 只决定用不用
      // 未覆盖：bne/blt/bge 等其它分支、jal/jalr 目标计算、减法/移位/逻辑运算与溢出。
      // 老师若问“Execute 测全了吗”，答：没有，这里只抽查 add 与 beq，完整性靠整机程序兜底。
    }
  }
}
