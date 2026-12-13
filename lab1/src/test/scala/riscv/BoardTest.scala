// ============================================================================
// 测试对象：两块开发板的顶层模块 board.z710.Top 与 board.z710v1_3.Top。
//           这是“整板级”仿真：Top 内部包含 CPU、内存、指令 ROM、ROM 加载器、
//           UART 和 LED 计数器，相当于把整块板子搬进仿真器里跑。
// 测试内容：两个用例结构完全一样，只是换了板子版本。各自把程序
//           say_goodbye.asmbin（源码 lab1/csrc/say_goodbye.c）装进对应 Top，
//           让它跑 50000 × 5 = 250000 个仿真时钟周期。
//           say_goodbye 程序做的事情：初始化栈指针、调用 main，main 把字符串
//           "Never gonna give you up~ ..." 逐字符写到 UART 的 MMIO 地址
//           0x40000010（每个字符之间用 waste_some_time(500) 空转延时），
//           打完一遍后 break 返回，随后在 init.S 的 loop 里死循环。
// 重要特点：本文件没有任何 expect 断言！它是一个“冒烟测试”（smoke test）：
//           只要能成功 elaboration（生成硬件）、仿真不崩溃、不超时，就算通过。
//           它证明的是“整板能连起来跑”，并不自动验证串口真的打出了字符串——
//           字符输出要靠 Top 里的 printf 把 UART 写数据打到仿真控制台，
//           靠人眼看控制台输出（或看 VCD 波形里的 tx 信号）来确认。
// 测试方法：test(new z710.Top(...)) 实例化被测顶层，withAnnotations 选用
//           Verilator 后端并写 VCD 波形（见 TestAnnotations.scala）；
//           循环里 c.clock.step(5) 推进时钟，poke rx 只是为了防超时，见下。
// 怎么运行：在 lab1 目录下执行
//             sbt "testOnly riscv.Z710_SayGoodbyeTest"
//             sbt "testOnly riscv.Z710v13_SayGoodbyeTest"
//           （注意类名里的下划线与 v13 写法要与代码完全一致。）
// 可能的验收问题：
//   问：这个测试没有 expect，凭什么说通过？
//   答：它只验证整板能 elaboration 并持续仿真 25 万周期不崩溃/不超时；
//       串口输出正确性不在断言范围内，要看控制台 printf 或波形确认。
//   问：为什么循环里要 poke rx？rx 不是串口接收脚吗？
//   答：poke 的值本身没用（原注释就写了 useless value），目的是周期性地与
//       仿真器交互、重置 ChiselTest 的超时计数，避免长时间 step 被判定超时；
//       程序本身也不读串口接收，所以 rx 给 0 给 1 都不影响运行。
//   问：50000 次循环、每次 step(5)，CPU 实际执行了多少条指令？
//   答：共 250000 个仿真周期；Top 里 CPU 是 4 分频（每 4 个周期一个 CPU
//       时钟沿），单周期 CPU 一拍一条指令，所以约执行 62500 条指令。
//       程序是 -O0 编译、每个字符后空转 waste_some_time(500)，这点周期
//       未必能把整串打完——但本测试没有断言，打到哪算哪，不影响通过。
//   问：z710 和 z710v1.3 两个 Top 有什么区别？
//   答：结构相同，主要差别是 clock_freq：z710 为 25MHz、v1.3 为 50MHz，
//       它影响 UART 波特率分频和 LED 闪烁计数；仿真周期数相同，所以两个
//       用例的写法一模一样，只是实例化的顶层类不同。
// ============================================================================

package riscv // 本文件属于 riscv 包，所以运行命令是 riscv.Z710_SayGoodbyeTest 这种全限定名

import board.z710.Top // 导入 z710 板的 Top 类（本文件实际用的是下面 z710.Top 的限定写法，这个 import 没有被直接用到）

import riscv.{Parameters, TestAnnotations} // TestAnnotations 提供仿真标注 annos；Parameters 在本文件里没有被用到
import chisel3._ // Chisel 核心库：提供 .U、.B 等硬件字面量语法（本文件用到了 (i % 2).U）
import chisel3.util.{is, switch} // Chisel 工具库的 switch/is 语法，本文件没有用到，属于冗余 import
import chiseltest._ // ChiselTest 库：提供 test(...)、poke、expect、clock.step 等测试 API
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest 的 FlatSpec 风格：用 behavior of / it should 描述用例
import board.{z710, z710v1_3, verilator} // 导入三个板级包：z710 与 z710v1_3 是两个被测顶层所在包，verilator 包在本文件没有用到


// 用例一：z710 板（clock_freq = 25MHz）跑 say_goodbye 程序
class Z710_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类：AnyFlatSpec 提供用例语法，ChiselScalatestTester 提供 test(...) 硬件测试入口
  behavior of "Z710 Board simulation" // ScalaTest 语法：声明下面用例描述的是“Z710 板仿真”的行为（字符串只是报告里的标题）
  it should "say goodbye " in { // 定义一个用例：标题为 say goodbye（末尾空格是原代码就有的，不影响运行）
    // test(new z710.Top("say_goodbye.asmbin"))：实例化 z710 顶层并把程序文件名传进去，
    // Top 内部的 InstructionROM 会按这个名字从 resources 里读 .asmbin 二进制程序；
    // withAnnotations(TestAnnotations.annos)：用 Verilator 后端仿真并写 VCD 波形；
    // { c => ... } 里 c 是被测模块的句柄，c.clock 是时钟、c.io 是顶层端口。
    test(new z710.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // （空行：原代码在这里留了一行空白）
      // 循环 50000 次：i 从 1 到 50000（to 包含两端，所以正好 50000 轮）。
      // 为什么不直接 c.clock.step(250000) 一步到位？因为 ChiselTest 有超时保护：
      // 长时间只 step 不 poke/expect 会被判定为测试卡死而报错。把长跑拆成
      // “step 一小段 + poke 一下”的循环，每轮 poke 都能重置超时计数。
      for (i <- 1 to 50000) { // i 是循环计数，从 1 数到 50000
        c.clock.step(5) // 推进 5 个仿真时钟周期；50000 轮合计 250000 个周期（CPU 4 分频，约 62500 拍指令）
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used（原注释：poke 一个没用的值，因为 rx 还没被用到）——i%2 在 0/1 间交替，只是为了防超时，程序不读串口接收，给什么都不影响结果
      } // 50000 轮循环结束，测试到此自然结束（没有 expect，所以只要没崩溃/没超时即通过；字符串打没打完不在检查范围内）
    } // test 的花括号结束：仿真收尾，写出 VCD 波形
  } // it should 用例定义结束
} // Z710_SayGoodbyeTest 类定义结束

// 用例二：z710 v1.3 板（clock_freq = 50MHz）跑同一个 say_goodbye 程序。
// 与用例一的唯一区别是实例化的顶层类换成 z710v1_3.Top，其余逐行相同。
class Z710v13_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类定义（类名里 v13 没有点，与包名 z710v1_3 的下划线写法不同，别混淆）
  behavior of "Z710v1.3 Board simulation" // 声明用例描述的是“Z710v1.3 板仿真”的行为
  it should "say goodbye " in { // 定义用例：标题同样是 say goodbye
    // 实例化 v1.3 版顶层，同样加载 say_goodbye.asmbin，同样用 Verilator + VCD 标注；
    // c 是被测模块句柄。v1.3 的 clock_freq 是 50MHz（z710 是 25MHz），
    // 影响 UART 波特率分频常数与 LED 计数，但仿真周期数与用例一相同。
    test(new z710v1_3.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      // （空行：原代码在这里留了一行空白）
      // 同样拆成 50000 轮、每轮 step(5)，合计 250000 个仿真周期，
      // 靠每轮的 poke 重置 ChiselTest 超时计数，避免长跑被误判卡死。
      for (i <- 1 to 50000) { // i 从 1 数到 50000，共 50000 轮
        c.clock.step(5) // 推进 5 个仿真时钟周期（CPU 4 分频下约相当于 1.25 拍指令）
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used（原注释同上）——交替 poke 0/1 只为防超时，rx 的值不影响程序运行
      } // 循环结束：无 expect 断言，没崩溃/没超时即通过（字符串打没打完不检查）
    } // test 的花括号结束：仿真收尾，写出 VCD 波形
  } // it should 用例定义结束
} // Z710v13_SayGoodbyeTest 类定义结束

// （文件末尾的两个空行是原代码就有的，不影响编译）

