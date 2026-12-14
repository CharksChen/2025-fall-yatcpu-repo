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

/*
先配置mstatus/mtvec，再注入中断/环境指令；检查interrupt_assert、跳转入口、mepc、mcause、mstatus；最后mret恢复执行。
*/
package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.{Parameters, TestAnnotations}
import riscv.core.{ALUOp1Source, ALUOp2Source, CLINT, CSR, CSRRegister, InstructionDecode, InstructionsNop, InstructionsRet, InstructionsEnv}
import riscv.core.InterruptCode

// 用人为输入模拟CPU，直接互连真实CLINT和CSR模块。
class CLINTCSRTestTopModule extends Module {
  val io = IO( new Bundle{
    val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val csr_regs_write_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val csr_regs_write_data = Input(UInt(Parameters.DataWidth))
    val csr_regs_write_enable = Input(Bool())
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))
    val instruction = Input(UInt(Parameters.DataWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))

    val jump_flag = Input(Bool())
    val jump_address = Input(UInt(Parameters.AddrWidth))

    val interrupt_assert = Output(Bool())
    val interrupt_handler_address = Output(UInt(Parameters.DataWidth))
    val csr_regs_read_data = Output(UInt(Parameters.DataWidth))
    val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
  })
  val csr_regs = Module(new CSR)
  val clint = Module(new CLINT)

  clint.io.instruction := io.instruction
  clint.io.instruction_address := io.instruction_address
  clint.io.interrupt_flag := io.interrupt_flag
  clint.io.jump_flag := io.jump_flag
  clint.io.jump_address := io.jump_address

  io.interrupt_handler_address := clint.io.interrupt_handler_address
  io.interrupt_assert := clint.io.interrupt_assert
  io.csr_regs_read_data := csr_regs.io.reg_read_data
  csr_regs.io.reg_write_address_id := io.csr_regs_write_address
  csr_regs.io.debug_reg_read_address := io.csr_regs_debug_read_address
  csr_regs.io.reg_write_data_ex := io.csr_regs_write_data
  csr_regs.io.reg_write_enable_id := io.csr_regs_write_enable
  csr_regs.io.reg_read_address_id := io.csr_regs_write_address
  io.csr_regs_debug_read_data := csr_regs.io.debug_reg_read_data

  csr_regs.io.clint_access_bundle <> clint.io.csr_bundle

}

class CLINTCSRTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "CLINTCSRTest of Single Cycle CPU"
  // 硬件中断测试：顺序指令、跳转指令、mret、同拍关闭MIE。
  it should "handle external interrupt" in {
    test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c =>

      // 配置：mtvec=中断入口 0x1144，mstatus=0x1888（MIE=1、MPIE=1）。
      c.io.jump_flag.poke(false.B)
      c.io.csr_regs_write_enable.poke(false.B)
      c.io.interrupt_flag.poke(0.U)
      c.clock.step()
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MTVEC)
      c.io.csr_regs_write_data.poke(0x1144L.U)
      c.clock.step()
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1888L.U)
      c.clock.step()
      c.io.csr_regs_write_enable.poke(false.B)


      // PC=0x1900顺序执行，按实验要求保存下一PC=0x1904。
      // handle interrupt when not jumping
      c.io.jump_flag.poke(false.B)
      c.io.instruction_address.poke(0x1900L.U)
      c.io.instruction.poke(InstructionsNop.nop)
      c.io.interrupt_flag.poke(InterruptCode.Timer0)
      
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1144L.U)
      c.clock.step()
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x1904L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x80000007L.U) // 最高位=异步中断，7=定时器中断
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U) // 进中断后 MIE 清 0、MPIE 保留，0x1888→0x1880

      c.clock.step(25)

      // mret跳回mepc，并通过MPIE恢复MIE。
      // mret from interrupt handler
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1904L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U) // mret 用 MPIE 恢复 MIE，回到 0x1888

      // 跳转指令遇中断时，返回点是跳转目标0x1990而不是PC+4。
      // handle interrupt when jumping
      c.io.jump_flag.poke(true.B)
      c.io.jump_address.poke(0x1990L.U)
      c.io.interrupt_flag.poke(2.U)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1144L.U)
      c.clock.step()
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x1990L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x8000000BL.U) // 最高位=异步中断，11=外部中断
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U)

      c.clock.step(25)

      // mret from interrupt handler
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1990L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U)
      c.io.instruction.poke(InstructionsNop.nop)

      // 同拍关闭MIE，CLINT应观察有效新状态，不能响应中断。
      // don't handle interrupt under certain situation
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1880L.U)
      c.io.interrupt_flag.poke(1.U)
      c.io.interrupt_assert.expect(false.B)
    }
  }



  // ecall与ebreak是同步trap，mcause最高位不标记异步中断。
  it should "handle environmental instructions" in {
    test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c =>
      val interrupt_entry = 0x1144L.U

      c.io.jump_flag.poke(false.B)
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1888L.U)  // write mstatus MIE = 1, MPIE = 1
      c.clock.step()
      c.io.csr_regs_write_address.poke(CSRRegister.MTVEC)
      c.io.csr_regs_write_data.poke(interrupt_entry)  // write mtvec to 0x1144
      c.clock.step()
      c.io.csr_regs_write_enable.poke(false.B)

      // 教学测试期待ecall的mepc=PC+4，与标准RISC-V通常保存触发指令地址不同。
      // ecall
      c.io.instruction.poke(InstructionsEnv.ecall)
      c.io.instruction_address.poke(0x2000L.U)
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.clock.step()  // poking ecall instruction at address 0x2000, expect CLINT to handle it

      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(interrupt_entry)

      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x2004L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x0000_000BL.U) // ecall from M-mode
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U)

      // mret from ecall handler
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x2004L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U) 

      // ebreak异常原因码为3，测试期待返回地址0x2008。
      // ebreak
      c.clock.step()
      c.io.instruction.poke(InstructionsEnv.ebreak)
      c.io.instruction_address.poke(0x2004L.U)
      c.clock.step()

      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(interrupt_entry)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x2008L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x0000_0003L.U) // breakpoint
    }
  }

}
