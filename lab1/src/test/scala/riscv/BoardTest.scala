// 板级仿真测试：Z710 / Z710 v1.3 顶层各跑一遍 say_goodbye.asmbin。
// 无 expect 断言，只跑足够多周期（5 万轮 x 5 拍），看程序能否正常跑完。
package riscv

import board.z710.Top

import riscv.{Parameters, TestAnnotations}
import chisel3._
import chisel3.util.{is, switch}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import board.{z710, z710v1_3, verilator}


// 用例：Z710 板上运行 say_goodbye 程序
class Z710_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710 Board simulation"
  it should "say goodbye " in {
    test(new z710.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // rx 尚未使用，随便 poke 个值
      }  
    }
  }
}

// 用例：Z710 v1.3 板上运行 say_goodbye 程序
class Z710v13_SayGoodbyeTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Z710v1.3 Board simulation"
  it should "say goodbye " in {
    test(new z710v1_3.Top("say_goodbye.asmbin")).withAnnotations(TestAnnotations.annos) { c => 
      
      for (i <- 1 to 50000) {
        c.clock.step(5)
        c.io.rx.poke((i % 2).U) // rx 尚未使用，随便 poke 个值
      }  
    }
  }
}


