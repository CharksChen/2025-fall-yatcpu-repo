// 板级仿真测试：两个 Z710 版本各跑 say_goodbye 程序，只推进时钟、不做断言（结果看波形/串口输出）。
// poke=驱动输入，step=推进时钟；rx 尚未使用，喂交替值只是占位。
// 与 lab1 板级测试同构：换的是 lab2 的 Top（CPU 带 CSR/CLINT），激励与判据不变。
// 验收要点：无 expect 的冒烟测试，跑完只说明未崩溃/未超时，不证明串口输出正确。
// 本文件不注入中断、不查 trap：中断路径由 CLINTCSRTest 与 SimpleTrapTest 覆盖，别混为一谈。
// 25 万拍（5 万轮×5 拍）是给分频/串口时序留的时间，是否跑完要看 VCD/串口日志。
package riscv

import board.z710.Top

import riscv.{Parameters, TestAnnotations}
import chisel3._
import chisel3.util.{is, switch}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import board.{z710, z710v1_3, verilator}


// Z710 原版板顶层。
// 刺激：实例化 Z710 Top 并加载 say_goodbye.asmbin；无额外输入序列。
// 期望：无 expect；只推进时钟。顶层连线/ROM 加载若有致命错误，通常表现为仿真异常或无输出。
// 覆盖限制：不核对 UART 字节、LED、PC 轨迹，也不测 rx 接收与定时中断。
class Z710_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710 Board simulation"
  it should "say goodbye " in {
    test(new z710.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      // i 同时作轮次计数和 rx 交替值来源；rx 未用，0/1 交替只是避免输入悬空/未驱动。
      // poke 在 step 之后：本轮 5 拍用的是上一轮设的 rx，时序细节对冒烟测试不重要。
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used
      }  
    }
  }
}

// Z710 v1.3 板顶层，与上一个仅 Top 不同。
// 刺激与期望同上，只是换成 v1.3 版顶层；两版各跑一遍是为了发现板级连线差异带来的问题。
// 若只有一版无输出，问题多半在该版 Top 的引脚/外设连接，而不在 CPU 核本身。
// 同样无断言：两版都“跑完”不等于两版输出一致，仍需人工比对串口/波形。
class Z710v13_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710v1.3 Board simulation"
  it should "say goodbye " in {
    test(new z710v1_3.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      // 与 Z710 版完全相同的激励：25 万拍 + rx 交替占位，保证两版可比。
      // 这里不读任何输出口，所以本用例对“输出对不对”没有任何证明力。
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used
      }  
    }
  }
}


