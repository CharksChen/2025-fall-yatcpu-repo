// 板级仿真测试：两个 Z710 版本各跑 say_goodbye 程序，只推进时钟、不做断言（结果看波形/串口输出）。
// poke=驱动输入，step=推进时钟；rx 尚未使用，喂交替值只是占位。
package riscv

import board.z710.Top

import riscv.{Parameters, TestAnnotations}
import chisel3._
import chisel3.util.{is, switch}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import board.{z710, z710v1_3, verilator}


// Z710 原版板顶层。
class Z710_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710 Board simulation"
  it should "say goodbye " in {
    test(new z710.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used
      }  
    }
  }
}

// Z710 v1.3 板顶层，与上一个仅 Top 不同。
class Z710v13_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710v1.3 Board simulation"
  it should "say goodbye " in {
    test(new z710v1_3.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // poke some useless value, since rx not yet used
      }  
    }
  }
}


