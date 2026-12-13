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
// 被测实现要点（riscv/core/RegisterFile.scala，答题时可对照）：
//   32 个寄存器是一个 RegInit 初始化为全 0 的 Vec；写是同步的——
//   when(!reset && write_enable && write_address =/= 0) 时才在时钟沿写入，
//   写地址为 0 被直接挡掉；读是异步的——read_data 由组合逻辑 Mux 给出，
//   读地址为 0 时强制输出 0，否则输出对应寄存器的当前值。所以 x0 恒零是
//   “写时挡、读时钳”双保险：即使内部数组第 0 项被写脏，读出来也永远是 0。
//   本测试只用了读端口 1（read_address1/read_data1）；读端口 2 和调试读端口
//   （debug_read_address/debug_read_data）与端口 1 是同样的 Mux 结构，
//   但本文件没有覆盖它们，write_enable=0 时不写也没有单独测。
// ChiselTest 语义速记（三个用例通用）：
//   test(new RegisterFile)：实例化被测模块并启动仿真；
//   withAnnotations(TestAnnotations.annos)：用 Verilator 后端并写 VCD 波形；
//   { c => ... }：c 是被测模块句柄，c.io 是它的端口，c.clock 是时钟；
//   poke(值)：把输入端口驱动为该值并一直保持，直到下次 poke 或 timescope 结束；
//   expect(值)：立刻检查输出端口当前是否等于该值，不推进时钟；
//   c.clock.step()：推进 1 个时钟周期，寄存器在时钟沿更新；
//   timescope { ... }：块内 poke 的信号在出块时自动恢复成进块前的值，
//                      但已经写进寄存器的状态不会被撤销。
// 怎么运行：在 lab1 目录下执行
//             sbt "testOnly riscv.singlecycle.RegisterFileTest"
// 可能的验收问题：
//   问：为什么写完要 step() 才能读到新值，读的时候却不用 step？
//   答：写是同步的，数据在时钟沿才存进寄存器；读是异步组合逻辑，
//       地址一 poke 上去，Mux 立刻选出对应寄存器的值，所以不用等时钟。
//   问：0xDEADBEEF 为什么后面要加 L？
//   答：它大于 Scala Int 的最大值（2^31-1），不加 L 字面量会溢出；
//       加 L 表示 Long，再用 .U 转成 Chisel 的无符号硬件常量。
//       选这个数是因为它位模式醒目（每位十六进制数字都非零），
//       读错任何一位都容易看出来。
//   问：x0 恒零靠什么保证？
//   答：两道防线——写侧 write_address=0 时不写入，读侧 read_address=0 时
//       Mux 强制输出 0。用例 2 验证的正是“写了也读不出来”。
//   问：同一周期既写又读同一个寄存器，读到旧值还是新值？
//   答：时钟沿到来之前读到旧值，沿之后读到新值（没有写直通/旁路）。
//       用例 3 读的是“写之前”和“沿之后”两个时刻；严格说它没有在
//       poke 写信号之后、step 之前再 expect 一次旧值，所以“沿前读旧值”
//       是由实现结构推出的，本用例没有直接断言这一点（老师追问可如此答）。
// ============================================================================

package riscv.singlecycle // 本文件属于 riscv.singlecycle 包，运行命令里要用这个全限定名

import chisel3._ // Chisel 核心库：提供 .U（无符号硬件常量）、.B（布尔硬件常量）等语法
import chiseltest._ // ChiselTest 库：提供 test、poke、expect、clock.step、timescope 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import riscv.TestAnnotations // 共用仿真标注：Verilator 后端 + 写 VCD 波形（见 TestAnnotations.scala）
import riscv.core.RegisterFile // 被测模块：寄存器堆

class RegisterFileTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 硬件测试入口
  behavior of "Register File of Single Cycle CPU" // 声明下面三个用例描述的是“单周期 CPU 的寄存器堆”的行为
  // 用例 1：写后读——往 x1 写 0xDEADBEEF，时钟沿后读 x1 应得到同一个值
  it should "read the written content" in { // 用例 1 的标题：能读出写进去的内容
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c => // 实例化一个全新的 RegisterFile 并启动仿真（每个用例都新建，互不影响）；c 是模块句柄
      timescope { // 开一个时间作用域：块内 poke 的写信号出块后自动恢复原值（默认 0），避免写使能一直拉高误写
        c.io.write_enable.poke(true.B) // 拉高写使能：告诉寄存器堆“这个周期要写”；true.B 是 Chisel 的布尔常量 true
        c.io.write_address.poke(1.U) // 写地址 = 1，即写 x1 号寄存器；1.U 是无符号硬件常量 1（地址位宽 5 位，因为 32 个寄存器需要 log2(32)=5 位）
        c.io.write_data.poke(0xDEADBEEFL.U) // 写数据 = 0xDEADBEEF，一个位模式醒目的 32 位魔法数；末尾 L 是因为它超过 Scala Int 上限，必须写成 Long 再转 .U
        c.clock.step() // 推进 1 个时钟周期：写是同步的，数据在这个时钟沿才真正存进 x1；没有这一步，读到的还是旧值 0
      } // timescope 结束：write_enable/write_address/write_data 恢复为进块前的值（0），但 x1 里已存入的数据保留
      c.io.read_address1.poke(1.U) // 读地址 1 = x1：把读端口 1 指向刚写过的寄存器
      c.io.read_data1.expect(0xDEADBEEFL.U) // 立刻检查读数据：读是异步组合逻辑，地址一给就出数据，所以不用 step 就应读到刚写入的 0xDEADBEEF；这证明“写后能读回”
    } // test 花括号结束：仿真收尾
  } // 用例 1 定义结束

  // 用例 2：x0 恒为 0——往 x0 写 0xDEADBEEF，读 x0 仍应是 0
  // （RISC-V 规定 0 号寄存器硬连线为 0，硬件上写 x0 会被忽略）
  it should "x0 always be zero" in { // 用例 2 的标题：x0 永远为零
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c => // 新建一个 RegisterFile 仿真（与用例 1 完全隔离，寄存器重新全零）
      timescope { // 时间作用域：块内的写信号 poke 出块后自动恢复
        c.io.write_enable.poke(true.B) // 拉高写使能，故意发起一次“合法”的写操作
        c.io.write_address.poke(0.U) // 但写地址 = 0，即试图写 x0——实现里 write_address =/= 0 的条件会把这次写挡掉
        c.io.write_data.poke(0xDEADBEEFL.U) // 写数据仍是醒目的 0xDEADBEEF：如果 x0 真被写进去，读出来立刻能看出来
        c.clock.step() // 推进 1 个时钟周期，给这次写“生效”的机会（若硬件没挡住，沿后 x0 就会变成 0xDEADBEEF）
      } // timescope 结束：写信号恢复默认，寄存器状态保留
      c.io.read_address1.poke(0.U) // 读地址 = 0，即读 x0
      c.io.read_data1.expect(0.U) // 期望读出 0：写侧挡写 + 读侧 Mux 钳零双保险，证明 x0 恒为 0，符合 RISC-V 规范
    } // test 花括号结束
  } // 用例 2 定义结束

  // 用例 3：读写时序——同一周期内先读（旧值），写操作在时钟沿后才生效
  it should "read the writing content" in { // 用例 3 的标题：能读到正在写的内容（指时钟沿之后）
    test(new RegisterFile).withAnnotations(TestAnnotations.annos) { c => // 新建 RegisterFile 仿真，32 个寄存器初始全为 0
      timescope { // 时间作用域：本用例的全部 poke 都在块内，出块后信号恢复，但寄存器内容保留
        // 还没写之前读 x2，期望是初始值 0
        c.io.read_address1.poke(2.U) // 读地址 = 2，即读 x2（换一个没用过的寄存器，避免与前两个用例混淆；其实每个用例都是新模块）
        c.io.read_data1.expect(0.U) // 期望 0：RegInit 把寄存器初始化为全 0，且还没写过 x2；异步读立刻出结果，不用 step
        // 发起写操作：往 x2 写 0xDEADBEEF（写在时钟沿才真正写入）
        c.io.write_enable.poke(true.B) // 拉高写使能
        c.io.write_address.poke(2.U) // 写地址 = 2，即写 x2，与上面读的是同一个寄存器——这是本用例的关键：读写同址
        c.io.write_data.poke(0xDEADBEEFL.U) // 写数据 = 0xDEADBEEF（注意：此刻还没 step，x2 里仍是旧值 0；本用例没有在此时再 expect 一次，见文件头说明）
        c.clock.step() // 推进 1 个时钟周期：时钟沿把 0xDEADBEEF 存进 x2，这是新旧值的分界点
        // 时钟沿过后读 x2，应得到刚写入的新值（读是异步的，不用等时钟沿）
        c.io.read_address1.poke(2.U) // 读地址再次 poke 为 2（其实一直是 2，重复 poke 只是把意图写清楚）
        c.io.read_data1.expect(0xDEADBEEFL.U) // 期望新值 0xDEADBEEF：沿后立刻能读到，证明写已生效且读是异步的
        c.clock.step() // 再推进 1 个周期：此时写使能还拉高着、写地址/数据没变，等于把同一个值又写了一遍 x2，结果不变；这一步主要是让时间再往前走一拍
      } // timescope 结束：write_enable 等信号恢复默认 0，不会再误写；x2 的内容保留
      // 出了 timescope 块再读一次 x2，值应保持为 0xDEADBEEF
      c.io.read_address1.poke(2.U) // 出块后重新 poke 读地址为 2（块内的 poke 已被撤销，读地址恢复成了 0，所以必须重新给）
      c.io.read_data1.expect(0xDEADBEEFL.U) // 期望仍是 0xDEADBEEF：证明 timescope 只撤销信号驱动、不撤销已写入的寄存器状态，数据能长期保持
    } // test 花括号结束
  } // 用例 3 定义结束

} // RegisterFileTest 类定义结束
