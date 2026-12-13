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
// 与学生补全部分的呼应（★重点）：被测模块 riscv/core/InstructionFetch.scala 里
//   lab1 要求补全的正是下面这个选择逻辑——instruction_valid 为真时，
//   jump_flag_id 为真则 pc := jump_address_id，否则 pc := pc + 4.U。
//   本测试的两个分支（case 0 / case 1）就是逐条在验这段补全代码：
//   case 0 验“不跳走 PC+4”，case 1 验“跳走 jump_address_id”。
//   PC 是模块里唯一的寄存器，RegInit 复位值为入口地址 0x1000
//   （ProgramCounter.EntryAddress = Parameters.EntryAddress）；
//   instruction_address 输出就是 pc 本身（组合直通），所以 step 一拍后
//   expect 到的地址就是新 PC。跳转信号 jump_flag_id / jump_address_id
//   在整机里由 Execute 模块算出（名字里的 id 是历史遗留，实际来自 EX），
//   本测试把它们当作外部输入直接 poke，单独验证取指模块的选择逻辑。
// 本测试没有覆盖的：instruction_valid=0 时 PC 保持不变、instruction 输出
//   NOP（0x00000013）；instruction_read_data 到 instruction 的直通。
//   全程 valid 都被 poke 为 true，instruction_read_data 从未 poke（保持 0），
//   instruction 输出也从未 expect——老师若问“valid 为假会怎样”，答案是
//   PC 不动、输出 NOP 指令让译码器收到无害指令，但本用例没有断言这一点。
// 怎么运行：在 lab1 目录下执行
//             sbt "testOnly riscv.singlecycle.InstructionFetchTest"
// 可能的验收问题：
//   问：为什么顺序执行是 PC+4 而不是 PC+1？
//   答：内存按字节寻址，RV32I 指令定长 32 位 = 4 字节，下一条指令的
//       地址就是当前地址加 4。
//   问：为什么每轮都要先 poke 再 step、最后 expect？顺序能换吗？
//   答：PC 是寄存器，poke 的 jump 信号决定“下一拍 PC 写什么”，必须先
//       把信号摆好再给时钟沿（step），沿后 pc 更新，expect 读到的才是
//       新地址；先 expect 后 step 读到的会是旧 PC。
//   问：pre 和 cur 是干什么的？
//   答：它们是测试里用 Scala 变量维护的“软件模型”：pre 记上一拍的 PC，
//       cur 算本拍期望的 PC，拿来和硬件输出比对。硬件对不对，就看它
//       是否始终跟得上这个模型。
//   问：随机测试为什么跳回的总是 0x1000？
//   答：跳转目标被固定 poke 成入口地址，图的是期望值好算（跳完必为
//       0x1000）；代价是没测任意跳转目标，但选择逻辑本身与目标值无关，
//       验“选哪一路”已经足够。随机数没设种子，每次运行的跳/不跳序列不同。
// ============================================================================

package riscv.singlecycle // 本文件属于 riscv.singlecycle 包，运行命令里要用这个全限定名

import chisel3._ // Chisel 核心库：提供 .U、.B 等硬件字面量语法（本文件用到了 true.B/false.B）
import chiseltest._ // ChiselTest 库：提供 test、poke、expect、clock.step 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import riscv.TestAnnotations // 共用仿真标注：Verilator 后端 + 写 VCD 波形（见 TestAnnotations.scala）
import riscv.Parameters // 全局参数（地址位宽、入口地址等）；本文件把入口地址写死成了 0x1000，没有直接引用它
import riscv.core.{ALUOp1Source, ALUOp2Source, InstructionFetch, InstructionTypes,ProgramCounter} // 被测模块 InstructionFetch 在这里；其余几个（ALUOp1Source 等）本文件没有用到，是冗余 import


import scala.math.pow // Scala 数学库的 pow（乘方），本文件没有用到，冗余 import
import scala.util.Random // Scala 随机数工具：下面用 Random.nextInt(2) 随机决定每轮跳还是不跳



class InstructionFetchTest extends AnyFlatSpec with ChiselScalatestTester{ // 测试类：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 硬件测试入口（注意原代码这里花括号前没空格）
  behavior of "InstructionFetch of Single Cycle CPU" // 声明用例描述的是“单周期 CPU 的取指模块”的行为
  it should "fetch instruction" in { // 定义用例：标题为 fetch instruction（取指）
    test(new InstructionFetch).withAnnotations(TestAnnotations.annos) { c => // 实例化取指模块并启动仿真（Verilator 后端 + 写波形）；c 是模块句柄，c.io 是端口、c.clock 是时钟。此时 PC 寄存器复位值为入口地址 0x1000
      // 入口地址：程序从 0x1000 开始执行，与 ProgramCounter.EntryAddress 一致
      val entry = 0x1000 // ★入口地址常量 0x1000：既是 PC 的复位值，也是每轮跳转时固定 poke 的跳转目标；写死数值而非引用 Parameters.EntryAddress，两处必须保持一致
      // pre：上一拍的 PC 值；cur：本拍期望的 PC 值（每轮开始前更新）
      var pre = entry // 软件模型变量 pre：记录“当前 PC 应该是多少”，初始等于入口地址（与硬件复位值对齐，这是第一轮能对上的前提）
      var cur = pre // 软件模型变量 cur：记录“本轮 step 后 PC 应该变成多少”，初始先等于 pre，每轮不跳时更新为 pre+4
      // 全程指令有效：instruction_valid 为真时 PC 才会更新
      c.io.instruction_valid.poke(true.B) // 把指令有效信号拉高并保持：valid 为真时取指模块才更新 PC（整机里这个信号来自 ROM 加载完成标志）；本测试全程不测 valid=0 的保持行为
      var x = 0 // 声明一个变量 x 并赋 0；注意下面 for 循环里的 x 是另一个同名变量（遮蔽了它），这个 x 实际没有被用到
      // 随机测试 101 轮，每轮随机决定跳或不跳
      for (x <- 0 to 100) { // 循环 101 轮：0 to 100 包含两端，共 101 次；x 只是计数，本轮做什么由随机数决定，与 x 的值无关
        Random.nextInt(2) match { // 生成 0 或 1 的随机数（nextInt(2) 返回 [0,2) 的整数），用 match 分两种情况；没设随机种子，每次运行序列不同
          case 0 => // 不跳转：下一拍 PC 应为上一拍 PC + 4（RV32I 定长 32 位指令）
            cur = pre + 4 // ★软件模型先算期望：不跳时新 PC = 旧 PC + 4（指令 4 字节、字节寻址）
            c.io.jump_flag_id.poke(false.B) // ★把跳转标志拉低：告诉取指模块本拍不跳（对应补全代码的 otherwise 分支 pc := pc + 4.U）；poke 的值会一直保持到下次 poke
            c.clock.step() // 推进 1 个时钟周期：时钟沿把新 PC 写进 pc 寄存器；只推 1 拍，因为单周期 CPU 一拍执行一条指令、PC 一拍更新一次
            c.io.instruction_address.expect(cur) // ★检查硬件输出：instruction_address 就是 pc 本身，期望等于模型算出的 cur=pre+4；这里直接传 Scala Int，ChiselTest 会自动转成硬件常量比对
            pre = pre + 4 // 模型同步前进：把 pre 更新为新 PC，供下一轮计算期望（与 cur 保持一致）
          case 1 => // 跳转：把跳转目标地址固定 poke 为入口地址，下一拍 PC 应回到 0x1000
            c.io.jump_flag_id.poke(true.B) // ★把跳转标志拉高：告诉取指模块本拍要跳（对应补全代码的 when(jump_flag_id) 分支 pc := jump_address_id）
            c.io.jump_address_id.poke(entry) // ★给出跳转目标地址 = 入口地址 0x1000（整机里这个地址由 Execute 算出，这里直接 poke）；选固定值是为了期望好算
            c.clock.step() // 推进 1 个时钟周期：时钟沿把跳转目标写进 pc 寄存器
            c.io.instruction_address.expect(entry) // ★检查硬件输出：期望 PC 已回到 0x1000，与之前走了多远无关——这证明跳转时选的是 jump_address_id 而不是 PC+4
            pre = entry // 模型同步：pre 重置为入口地址，下一轮从 0x1000 重新算起（cur 本轮没更新，但下一轮不跳时会用 pre 重算，所以不影响）
        } // match 结束：本轮二选一处理完毕
      } // 101 轮随机循环结束：跳与不跳交替出现，硬件 PC 全程与软件模型一致才算通过

      } // test 花括号结束（原代码这里多缩进了一格，只是排版问题）：仿真收尾，写出 VCD 波形
    } // it should 用例定义结束
} // InstructionFetchTest 类定义结束
