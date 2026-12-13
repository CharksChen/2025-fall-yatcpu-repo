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
// 被测实现要点（riscv/core/Execute.scala，答题时可对照）：
//   Execute 是纯组合逻辑（没有寄存器）：指令进来后，ALUControl 按
//   opcode/funct3/funct7 决定 ALU 做什么运算；两个 Mux 按 aluop1_source /
//   aluop2_source 选 ALU 的两个操作数（这正是 lab1 在 Execute 里补全的
//   三根线：alu.io.func、alu.io.op1、alu.io.op2）；if_jump_flag 由
//   “是 jal / jalr / 条件分支且条件成立”组合算出；if_jump_address 恒为
//   immediate + (jalr ? reg1_data : instruction_address)，无条件计算，
//   跳不跳只由 if_jump_flag 决定。mem_alu_result 就是 ALU 结果，
//   名字里的 mem 是因为访存指令拿它当内存地址用。
//   因为是纯组合逻辑，poke 完立刻 expect 也能对；本测试每轮多 step() 一拍
//   只是把节奏对齐到时钟，输入在 step 前后保持不变，所以结果不受影响。
// 怎么运行：在 lab1 目录下执行
//             sbt "testOnly riscv.singlecycle.ExecuteTest"
// 可能的验收问题：
//   问：add 段为什么不用 poke aluop1_source / aluop2_source？
//   答：没 poke 的输入保持初始值 0，而 0 正好编码“选寄存器”
//       （ALUOp1Source.Register=0、ALUOp2Source.Register=0），R 型 add
//       本来就该两个操作数都选寄存器，所以不 poke 也对；被注释掉的
//       三行就是原本显式 poke 0 的写法。
//   问：随机数为什么用 nextInt(429496729) 这个怪数？
//   答：429496729 约为 2^32 的十分之一，两个操作数都小于它、和小于
//       2^30，Scala Int 相加不会溢出，期望值 result 才可信；代价是
//       没测到 32 位溢出回绕和高位为 1 的情况。
//   问：beq 不等时为什么 if_jump_address 还是 4？
//   答：跳转地址是组合逻辑无条件算出的（PC+立即数），if_jump_flag
//       只决定取指模块“用不用”这个地址，不影响地址本身的计算。
//   问：beq 的立即数 2 是从指令里译出来的吗？
//   答：不是。Execute 不译立即数，立即数由译码模块提取后经 immediate
//       端口送入；本测试直接 poke immediate=2。指令机器码里编码的
//       偏移也正好是 2，两者一致，但 Execute 只认端口上的值。
//       另外偏移 2 不是 4 的倍数，真实程序里分支目标要 4 字节对齐，
//       这里只是拿小数字验证加法，属合成用例。
// ============================================================================

package riscv.singlecycle // 本文件属于 riscv.singlecycle 包，运行命令里要用这个全限定名

import chisel3._ // Chisel 核心库：提供 .U 等硬件字面量语法
import chiseltest._ // ChiselTest 库：提供 test、poke、expect、clock.step 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import riscv.TestAnnotations // 共用仿真标注：Verilator 后端 + 写 VCD 波形（见 TestAnnotations.scala）
import riscv.core.{ALUOp1Source, ALUOp2Source, Execute, InstructionTypes} // 被测模块 Execute 在这里；ALUOp1Source 等三个本文件没有直接引用（选择信号是直接 poke 数字 1 的），是冗余 import

class ExecuteTest extends AnyFlatSpec with ChiselScalatestTester{ // 测试类：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 入口（原代码花括号前没空格）
  behavior of "Execute of Single Cycle CPU" // 声明用例描述的是“单周期 CPU 的执行模块”的行为
  it should "execute correctly" in { // 定义用例：标题为 execute correctly（正确执行）；两段测试都在这一个用例里顺序跑
    test(new Execute).withAnnotations(TestAnnotations.annos) { c => // 实例化 Execute 并启动仿真（Verilator + 写波形）；c 是模块句柄。未 poke 的输入初始为 0

      // ---- 第一段：add 指令测试 ----
      // 指令 0x001101b3：add x3, x2, x1（x3 = x2 + x1）
      // 机器码拆解：opcode = 0110011（R 型），rd = 3，funct3 = 000，
      //            rs1 = 2，rs2 = 1，funct7 = 0000000（表示 add）
      // 逐字段对照 32 位：funct7[31:25]=0000000，rs2[24:20]=00001，
      // rs1[19:15]=00010，funct3[14:12]=000，rd[11:7]=00011，opcode[6:0]=0110011。
      // Execute 只看 opcode/funct3/funct7 来决定运算（ALUControl 查表：
      // R 型 + funct3=000 + funct7(5)=0 → add；funct7(5)=1 则是 sub）；
      // rd/rs1/rs2 字段 Execute 不用，寄存器数据由 reg1_data/reg2_data 端口直接送入。
      c.io.instruction.poke(0x001101b3L.U) //x3 =  x2 + x1（原注释）——把 add 指令机器码 poke 到指令输入端并保持，整个第一段 101 轮都用这条指令；末尾 L 是 Long 后缀，再 .U 转硬件常量
      // 下面三行被注释掉了：immediate、aluop1_source、aluop2_source 不 poke，
      // 默认值就是 0，即两个操作数都选寄存器（ALUOp1Source.Register /
      // ALUOp2Source.Register），这正是 R 型 add 该走的通路，所以不用再 poke
      //c.io.immediate.poke(0.U)
      //c.io.aluop1_source.poke(0.U)
      //c.io.aluop2_source.poke(0.U)
      // 上面三行是被注释掉的代码（不是注释说明）：它们原本显式把立即数和两个
      // 操作数选择信号 poke 成 0。注释掉之后靠“未 poke 输入保持初始 0”达到
      // 同样效果：aluop1_source=0 选 reg1_data，aluop2_source=0 选 reg2_data。
      // instruction_address 同样没 poke、保持 0，但 add 不用 PC，无影响。

      var x = 0 // 声明变量 x=0；下面 for 循环里的 x 是另一个同名变量遮蔽了它，这个 x 没有被用到
      // 随机跑 101 轮，每轮生成两个随机 32 位操作数
      for (x <- 0 to 100) { // 循环 101 轮（0 to 100 包含两端）；x 只是计数，每轮换一组随机操作数重复验 add
        val op1 = scala.util.Random.nextInt(429496729) // 随机操作数 1：nextInt(n) 返回 [0, n) 的整数，所以 op1 在 0～429496728 之间（约 2^28.7），保证两数之和不溢出 Scala Int
        val op2 = scala.util.Random.nextInt(429496729) // 随机操作数 2：范围同上；没设随机种子，每次运行数据不同，覆盖面靠多轮随机撞
        val result = op1 + op2 // 软件模型算期望和：用 Scala 的普通整数加法算出正确答案，待会儿和硬件 ALU 结果比对；和小于约 8.6 亿，不会溢出
        // 下面这行生成的随机地址没有在测试里使用，不影响测试结果
        val addr = scala.util.Random.nextInt(32) // 生成 0～31 的随机数（像寄存器编号），但之后从未使用，是无用变量；它只会多消耗一次随机数，不影响断言

        // 把两个随机操作数送进 Execute 的寄存器数据输入端
        c.io.reg1_data.poke(op1.U) // 操作数 1 送到 reg1_data 端口（模拟寄存器堆读出的 rs1 值）；op1.U 把 Scala Int 转成硬件常量
        c.io.reg2_data.poke(op2.U) // 操作数 2 送到 reg2_data 端口（模拟 rs2 的值）；aluop2_source=0，所以 ALU 的 op2 选这一路

        c.clock.step() // 推进 1 个时钟周期：Execute 是纯组合逻辑、没有寄存器，这一步不是必需的，只是把检查节奏对齐到时钟；输入保持不变，输出在 step 前后一样
        // ALU 结果应等于两操作数之和（Scala 里算的期望值与硬件结果比对）
        c.io.mem_alu_result.expect(result.U) // ★核心断言：ALU 结果应等于 op1+op2；这同时验证了 ALUControl 把这条指令译成 add、两个操作数 Mux 都选了寄存器、ALU 加法本身正确
        // add 不是跳转指令，跳转标志应为 0
        c.io.if_jump_flag.expect(0.U) // 断言不跳转：add 的 opcode 既不是 jal/jalr 也不是 B 型，if_jump_flag 必须为 0；expect(0.U) 用无符号 0 与布尔输出比对
      } // 101 轮随机 add 循环结束

      // ---- 第二段：beq 指令测试 ----
      // 指令 0x00208163：beq x1, x2, 2（若 x1 == x2 则跳到 PC + 2）
      // 机器码拆解：opcode = 1100011（B 型），funct3 = 000（beq），
      //            rs1 = 1，rs2 = 2，立即数 = 2
      // 逐字段对照：imm[12]=0，imm[10:5]=000000，rs2[24:20]=00010，
      // rs1[19:15]=00001，funct3[14:12]=000（beq），imm[4:1]=0001，
      // imm[11]=0，opcode[6:0]=1100011，拼出立即数 = 2（最低位恒补 0）。
      // Execute 判断分支只看 opcode=B 型且 funct3=000，再比较 reg1/reg2 是否相等。
      c.io.instruction.poke(0x00208163L.U) //pc + 2 if x1 === x2（原注释：x1 等于 x2 时跳到 PC+2）——把指令从 add 换成 beq，poke 会覆盖上一段的值
      // 当前指令地址 PC 固定为 2，跳转目标 = PC + 立即数 = 2 + 2 = 4
      c.io.instruction_address.poke(2.U) // 模拟当前 PC=2：选小数字是为了期望目标地址好算（2+2=4）；真实 PC 是 0x1000 起的地址，这里是合成用例
      c.io.immediate.poke(2.U) // 立即数端口 poke 2：模拟译码模块已把 B 型立即数提取并符号扩展后送进来；Execute 自己不译立即数，只认这个端口
      // ALU 操作数 1 选指令地址（算目标地址 PC + 立即数），操作数 2 选立即数
      c.io.aluop1_source.poke(1.U) // 操作数 1 选择信号=1，即 ALUOp1Source.InstructionAddress：ALU 的 op1 选 PC（译码模块对 B 型就是这样给的）
      c.io.aluop2_source.poke(1.U) // 操作数 2 选择信号=1，即 ALUOp2Source.Immediate：ALU 的 op2 选立即数；于是 ALU 算 PC+立即数，mem_alu_result 也会是 4（本段没有断言它）
      c.clock.step() // 推进 1 个周期：组合逻辑本不需要，作用是让新 poke 的指令/信号稳定一拍再进入下面两种情况（此时 reg1/reg2 还是上一段最后一轮的随机值，不做断言）

      // 情况 1：相等（x1 = 9，x2 = 9），应当跳转
      c.io.reg1_data.poke(9.U) // rs1 的值 poke 为 9（模拟 x1=9）；选小数字便于口算
      c.io.reg2_data.poke(9.U) // rs2 的值也 poke 为 9（模拟 x2=9）：两数相等，beq 条件成立
      c.clock.step()//add（原注释：这一拍之后看结果）——推进 1 个周期再检查（组合逻辑其实 poke 完即可 expect，step 只是对齐节奏）
      c.io.if_jump_flag.expect(1.U) // ★断言应当跳转：opcode 是 B 型、funct3=000 是 beq、reg1==reg2 三个条件齐备，if_jump_flag 必须为 1
      c.io.if_jump_address.expect(4.U) // ★断言跳转目标 = PC + 立即数 = 2 + 2 = 4：验证 if_jump_address 的加法通路（非 jalr 时用 instruction_address 做基址）

      // 情况 2：不等（x1 = 9，x2 = 19），不应当跳转
      c.io.reg1_data.poke(9.U) // rs1 仍为 9
      c.io.reg2_data.poke(19.U) // rs2 改为 19：与 9 不等，beq 条件不成立（只改一个数，控制变量，只验“相等与否”这一件事）
      c.clock.step() // 推进 1 个周期再检查（同上，组合逻辑不需要，节奏对齐）
      c.io.if_jump_flag.expect(0.U) // ★断言不跳转：条件不成立时 if_jump_flag 必须为 0，取指模块将走 PC+4 顺序执行
      // 注意：跳转地址仍然是 4——跳转地址是无条件算出来的，
      // if_jump_flag 只决定“用不用这个地址”，不影响地址本身的计算
      c.io.if_jump_address.expect(4.U) // ★断言跳转地址仍为 4：地址通路与条件判断互相独立，老师最爱问这一行——不跳不等于地址清零，地址算了但不用
    } // test 花括号结束：仿真收尾，写出 VCD 波形
  } // it should 用例定义结束
} // ExecuteTest 类定义结束
