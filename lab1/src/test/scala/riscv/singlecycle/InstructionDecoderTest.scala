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
// 测试对象：InstructionDecode（译码模块）
// 测试内容：对每种类型各取一条代表性指令，检查译码输出的全部控制信号是否正确。
// 测试方法：用 poke 把一条指令的 32 位机器码送进译码器输入端，然后用 expect
//           逐项检查输出：ALU 操作数选择、立即数、寄存器读写地址/使能、
//           访存使能、写回数据来源。测完一条就 c.clock.step() 推进一步时钟，
//           再 poke 下一条指令。
// 覆盖的 9 条指令：L 型 lw、S 型 sw、I 型 andi、B 型 bge、R 型 add、
//                  U 型 lui、J 型 jal、I 型 jalr、U 型 auipc。
// ============================================================================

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

      // ---- L 型：lw x3, 4(x1)（从内存读一个字到 x3，地址 = x1 + 4）----
      // 机器码拆解：opcode = 0000011（L 型），rd = 3，funct3 = 010（lw），
      //            rs1 = 1，立即数 = 指令 31:20 位 = 4（L 型与 I 型共用同一种立即数格式）
      c.io.instruction.poke(0x0040A183L.U)  // lw x3, 4(x1)
      // ALU 操作数 1 来自寄存器（访存地址 = rs1 + 立即数，基址在寄存器里）
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      // ALU 操作数 2 来自立即数（地址偏移 4 不是寄存器里的值）
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      // 提取出的立即数就是偏移量 4
      c.io.ex_immediate.expect(4.U)
      // 读 rs1（x1）作基址
      c.io.regs_reg1_read_address.expect(1.U)
      // load 指令要写寄存器（把读到的数据存进 rd）
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      // 写回数据来自内存（不是 ALU 结果，ALU 在这里只负责算地址）
      c.io.wb_reg_write_source.expect(RegWriteSource.Memory)
      // 只有 L 型读内存
      c.io.memory_read_enable.expect(true.B)
      c.io.memory_write_enable.expect(false.B)
      c.clock.step()


      // ---- S 型：sw x10, 4(x0)（把 x10 的值存到内存，地址 = x0 + 4）----
      // 机器码拆解：opcode = 0100011（S 型），rs2 = 10（待存的数据），rs1 = 0，
      //            funct3 = 010（sw），立即数 = 4（S 型立即数由 31:25 与 11:7 位拼成）
      c.io.instruction.poke(0x00a02223L.U) // sw x10, 4(x0)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(4.U)
      c.io.regs_reg1_read_address.expect(0.U)
      // 读 rs2（x10）作待写入的数据
      c.io.regs_reg2_read_address.expect(10.U)
      // 只有 S 型写内存
      c.io.memory_write_enable.expect(true.B)
      // store 指令写的是内存，不写寄存器
      c.io.reg_write_enable.expect(false.B)
      c.clock.step()


      // ---- I 型：andi x3, x9, 24（x3 = x9 & 24）----
      // 机器码拆解：opcode = 0010011（I 型），rd = 3，funct3 = 111（andi），
      //            rs1 = 9，立即数 = 指令 31:20 位 = 24
      c.io.instruction.poke(0x0184F193L.U) // andi x3, x9, 24
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(24.U)
      c.io.regs_reg1_read_address.expect(9.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      // I 型算术指令的结果来自 ALU
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()


      // ---- B 型：bge x2, x4, 16（若 x2 >= x4（有符号）则跳到 PC + 16）----
      // 机器码拆解：opcode = 1100011（B 型），funct3 = 101（bge），rs1 = 2，rs2 = 4，
      //            立即数 = 16（B 型立即数由 31/7/30:25/11:8 位拼成，最低位补 0）
      c.io.instruction.poke(0x00415863L.U) // bge x2, x4, 16
      // ALU 操作数 1 选指令地址 PC：分支目标地址 = PC + 立即数，由 ALU 做加法
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(16.U)
      // 分支要比较两个寄存器，所以 rs1、rs2 都要读
      c.io.regs_reg1_read_address.expect(2.U)
      c.io.regs_reg2_read_address.expect(4.U)
      c.clock.step()


      // ---- R 型：add x3, x1, x2（x3 = x1 + x2）----
      // 机器码拆解：opcode = 0110011（R 型），rd = 3，funct3 = 000，rs1 = 1，
      //            rs2 = 2，funct7 = 0000000（funct7(5)=0 表示 add，为 1 则是 sub）
      c.io.instruction.poke(0x002081b3L.U) // add
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      // 只有 R 型的 ALU 操作数 2 来自寄存器（两个操作数都在寄存器里）
      c.io.ex_aluop2_source.expect(ALUOp2Source.Register)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.regs_reg2_read_address.expect(2.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      c.clock.step()


      // ---- U 型：lui x5, 2（x5 = 2 << 12）----
      // 机器码拆解：opcode = 0110111（lui），rd = 5，立即数 = 指令 31:12 位 = 2，
      //            译码后左移 12 位得到 2 << 12 = 8192
      c.io.instruction.poke(0x000022b7L.U)  // lui x5, 2
      // 译码把 rs1 读地址强制为 0 号寄存器（x0 恒为 0），lui 不需要读寄存器
      c.io.regs_reg1_read_address.expect(0.U)
      // 注意：lui 的 ALU 操作数 1 选寄存器而不是 PC，因为 lui 是用 ALU 算
      // 0 + (imm << 12)，操作数 1 就是 x0 的值 0；见译码模块对 lui 的处理
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register) // little special, see how ID and EX treat lui
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.io.ex_immediate.expect((2 << 12).U)
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()


      // ---- J 型：jal x5, 8（跳到 PC + 8，并把返回地址 PC + 4 存进 x5）----
      // 机器码拆解：opcode = 1101111（jal），rd = 5，立即数 = 8
      //            （J 型立即数由 31/19:12/20/30:21 位拼成，最低位补 0）
      c.io.instruction.poke(0x008002efL.U) // jal x5, 8
      // 跳转目标 = PC + 立即数，所以 ALU 操作数 1 选指令地址
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(8.U)
      // 写回数据是下一条指令地址 PC + 4（返回地址），不是 ALU 结果
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.clock.step()


      // ---- I 型：jalr x5, x1, 8（跳到 x1 + 8，并把返回地址 PC + 4 存进 x5）----
      // 机器码拆解：opcode = 1100111（jalr），rd = 5，funct3 = 000，rs1 = 1，
      //            立即数 = 指令 31:20 位 = 8
      c.io.instruction.poke(0x008082E7L.U)  // jalr x5, x1, 8
      // 与 jal 不同：jalr 的目标地址 = 寄存器值 + 立即数，基址在寄存器里
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.ex_immediate.expect(8.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.clock.step()


      // ---- U 型：auipc x2, 7（x2 = PC + (7 << 12)）----
      // 机器码拆解：opcode = 0010111（auipc），rd = 2，立即数 = 指令 31:12 位 = 7，
      //            译码后左移 12 位得到 7 << 12
      c.io.instruction.poke(0x00007117L.U) // auipc x2, 7
      // auipc 是 PC + 立即数，所以 ALU 操作数 1 选指令地址（与 lui 的关键区别）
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
