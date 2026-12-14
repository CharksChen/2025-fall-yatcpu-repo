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

// 测试 InstructionDecode（译码）：9 条代表指令逐条 poke 机器码，
// expect 查全部控制信号（操作数来源、立即数、寄存器/访存使能、写回来源），测完 step 一拍换下一条。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.{ALUOp1Source, ALUOp2Source, RegWriteSource, InstructionDecode, InstructionTypes}

class InstructionDecoderTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "InstructionDecoder of Single Cycle CPU"
  it should "produce correct control signal" in {
    test(new InstructionDecode).withAnnotations(TestAnnotations.annos) { c =>

      // lw x3, 4(x1)：地址=寄存器+立即数，写回来自内存，只读内存
      c.io.instruction.poke(0x0040A183L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(4.U)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.Memory)
      c.io.memory_read_enable.expect(true.B)
      c.io.memory_write_enable.expect(false.B)
      c.clock.step()


      // sw x10, 4(x0)：读 rs2 作存入数据，只写内存、不写寄存器
      c.io.instruction.poke(0x00a02223L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(4.U)
      c.io.regs_reg1_read_address.expect(0.U)
      c.io.regs_reg2_read_address.expect(10.U)
      c.io.memory_write_enable.expect(true.B)
      c.io.reg_write_enable.expect(false.B)
      c.clock.step()


      // andi x3, x9, 24：立即数 24，写回 ALU 结果
      c.io.instruction.poke(0x0184F193L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(24.U)
      c.io.regs_reg1_read_address.expect(9.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()


      // bge x2, x4, 16：目标=PC+16，比较需读 rs1/rs2
      c.io.instruction.poke(0x00415863L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(16.U)
      c.io.regs_reg1_read_address.expect(2.U)
      c.io.regs_reg2_read_address.expect(4.U)
      c.clock.step()


      // add x3, x1, x2：两操作数都来自寄存器（仅 R 型如此）
      c.io.instruction.poke(0x002081b3L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Register)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.regs_reg2_read_address.expect(2.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      c.clock.step()


      // lui x5, 2：立即数左移 12 位；操作数 1 取 x0(=0) 而非 PC，即 0+(2<<12)（较特殊）
      c.io.instruction.poke(0x000022b7L.U)
      c.io.regs_reg1_read_address.expect(0.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.io.ex_immediate.expect((2 << 12).U)
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()


      // jal x5, 8：目标=PC+8，写回返回地址 PC+4
      c.io.instruction.poke(0x008002efL.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(8.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.clock.step()


      // jalr x5, x1, 8：目标=寄存器+8（区别于 jal 的 PC+立即数），写回 PC+4
      c.io.instruction.poke(0x008082E7L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.ex_immediate.expect(8.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.clock.step()


      // auipc x2, 7：x2=PC+(7<<12)，操作数 1 取 PC（区别于 lui）
      c.io.instruction.poke(0x00007117L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect((7 << 12).U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(2.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()

    }
  }
}
