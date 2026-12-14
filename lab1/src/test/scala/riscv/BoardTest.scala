// 板级仿真测试：Z710 / Z710 v1.3 顶层各跑一遍 say_goodbye.asmbin。
// 无 expect 断言，只跑足够多周期（5 万轮 x 5 拍），看程序能否正常跑完。
// 验收要点：这是冒烟/集成测试，不是功能断言测试；跑完只说明仿真未崩溃/未超时，
// 不能证明串口输出内容正确。老师若问“expect 在哪”，答：本文件没有，靠波形与输出人工看。
// 每轮 step(5)：顶层内部有时钟分频/串口时序，5 拍一轮共 25 万拍，给程序留足运行时间；
// 具体是否跑完 say_goodbye 需结合 VCD/串口日志判断，循环次数本身不是完成标志。
package riscv

import board.z710.Top

import riscv.{Parameters, TestAnnotations}
import chisel3._
import chisel3.util.{is, switch}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import board.{z710, z710v1_3, verilator}


// 用例：Z710 板上运行 say_goodbye 程序
// 刺激：实例化 Z710 Top 并加载 say_goodbye.asmbin；无额外输入序列。
// 期望：无 expect；只推进时钟。顶层连线/ROM 加载若有致命错误，通常表现为仿真异常或无输出。
// 覆盖限制：不核对 UART 字节、LED、PC 轨迹，也不测 rx 接收路径。
class Z710_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710 Board simulation"
  it should "say goodbye " in {
    test(new z710.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      // i 同时作轮次计数和 rx 交替值来源；rx 未用，0/1 交替只是避免输入悬空/未驱动。
      // 注意 poke 在 step 之后：本轮 5 拍用的是上一轮设的 rx，时序细节对本冒烟测试不重要。
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // rx 尚未使用，随便 poke 个值
      }  
    }
  }
}

// 用例：Z710 v1.3 板上运行 say_goodbye 程序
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
        c.io.rx.poke((i % 2).U) // rx 尚未使用，随便 poke 个值
      }  
    }
  }
}


