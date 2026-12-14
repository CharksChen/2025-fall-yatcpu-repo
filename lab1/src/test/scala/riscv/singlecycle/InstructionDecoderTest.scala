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
// 策略：定向抽查 9 条代表指令，覆盖 I/S/B/R/U/J 等格式的控制信号组合。
// 译码是组合逻辑：poke 机器码后不 step 即可 expect；每条末尾 step 只是分隔/推进仿真。
// 查的是“控制信号对不对”，不查数据通路算得对不对（那是 Execute/整机测试的事）。
// 【验收重点】每条只查关键信号子集，未 expect 的信号不等于为 0，只是本用例没验。

package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.{ALUOp1Source, ALUOp2Source, RegWriteSource, InstructionDecode, InstructionTypes}

// 单个 it 内顺序测 9 条指令，共用一个 InstructionDecode 实例，靠重新 poke 覆盖上一条输入。
// 读法：先看汇编注释，再对机器码字段，最后看 expect 的来源/使能/写回三类信号。
class InstructionDecoderTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "InstructionDecoder of Single Cycle CPU"
  it should "produce correct control signal" in {
    test(new InstructionDecode).withAnnotations(TestAnnotations.annos) { c =>

      // lw x3, 4(x1)：地址=寄存器+立即数，写回来自内存，只读内存
      // 字段：imm=4, rs1=x1, funct3=010(lw), rd=x3；地址由 Execute 算 x1+4。
      // 期望要点：写回来源=Memory 而非 ALUResult，因为 ALU 结果只是地址、数据来自内存。
      // 只读不写内存（read=1, write=0）；未查 rs2 地址——lw 本就不读 rs2。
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
      // 字段：rs2=x10 是要存的数据，rs1=x0 是基址，S 型立即数拼出偏移 4。
      // 期望要点：必须同时读 rs1(算地址)与 rs2(取数据)，这是 store 与 load 的关键区别。
      // 不写寄存器（无 rd），只写内存；未查 wb 来源，因为不写回时该信号无意义。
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
      // 字段：imm=24, rs1=x9, funct3=111(andi), rd=x3；立即数需符号扩展后参与与运算。
      // 期望要点：操作数2选立即数、写回 ALUResult，与 lw 的 Memory 写回形成对照。
      // 未查访存使能（应均为 0），也未测负立即数的符号扩展。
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
      // 字段：rs1=x2, rs2=x4, B 型立即数拼出偏移 16，funct3=101(bge，有符号大于等于)。
      // 期望要点：操作数1选 PC 而非寄存器，因为 ALU 要算跳转目标 PC+16；比较数据另走 rs1/rs2。
      // 【验收重点】分支的目标计算与条件比较是两条路，别把 ex_aluop 来源误读成比较操作数来源。
      c.io.instruction.poke(0x00415863L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(16.U)
      c.io.regs_reg1_read_address.expect(2.U)
      c.io.regs_reg2_read_address.expect(4.U)
      c.clock.step()


      // add x3, x1, x2：两操作数都来自寄存器（仅 R 型如此）
      // 字段：rs2=x2, rs1=x1, funct3=000, rd=x3，opcode=0110011(R 型)。
      // 期望要点：两个操作数都选寄存器，这是 9 条里唯一 op2=Register 的情形。
      // 未查立即数（R 型无立即数）与访存使能；写回来源应为 ALUResult 但此处未 expect。
      c.io.instruction.poke(0x002081b3L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.Register)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Register)
      c.io.regs_reg1_read_address.expect(1.U)
      c.io.regs_reg2_read_address.expect(2.U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(3.U)
      c.clock.step()


      // lui x5, 2：立即数左移 12 位；操作数 1 取 x0(=0) 而非 PC，即 0+(2<<12)（较特殊）
      // 字段：U 型立即数 2 放在高 20 位，rd=x5；ex_immediate 已左移 12 位得 0x2000。
      // 期望要点：本设计让 rs1 地址=0、操作数1取 x0 的 0，于是 ALU 算 0+0x2000。
      // 【验收重点】这是实现技巧而非 ISA 要求；老师问 lui 为何读 x0，就答借 ALU 做加法。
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
      // 字段：J 型立即数拼出偏移 8，rd=x5；目标 PC+8 由操作数1=PC、操作数2=立即数算出。
      // 期望要点：写回来源=NextInstructionAddress(PC+4) 作返回地址，与目标地址是两个不同的值。
      // 未查 rs1/rs2——jal 不读寄存器，偏移完全来自指令本身。
      c.io.instruction.poke(0x008002efL.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect(8.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.NextInstructionAddress)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(5.U)
      c.clock.step()


      // jalr x5, x1, 8：目标=寄存器+8（区别于 jal 的 PC+立即数），写回 PC+4
      // 字段：imm=8, rs1=x1, rd=x5；目标=x1+8，所以操作数1必须选寄存器而非 PC。
      // 期望要点：与 jal 对照——同为写回 PC+4，区别只在目标基址是寄存器还是 PC。
      // 未覆盖 jalr 目标最低位清零（&~1）的 ISA 细节，本测试只查译码信号。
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
      // 字段：U 型立即数 7 左移 12 位得 0x7000，rd=x2；结果=PC+0x7000。
      // 期望要点：与 lui 对照——同为 U 型，auipc 操作数1选 PC，lui 选 x0，这是两者的分水岭。
      // 写回 ALUResult；未测大立即数/高位为 1 时的位模式。
      c.io.instruction.poke(0x00007117L.U)
      c.io.ex_aluop1_source.expect(ALUOp1Source.InstructionAddress)
      c.io.ex_aluop2_source.expect(ALUOp2Source.Immediate)
      c.io.ex_immediate.expect((7 << 12).U)
      c.io.reg_write_enable.expect(true.B)
      c.io.reg_write_address.expect(2.U)
      c.io.wb_reg_write_source.expect(RegWriteSource.ALUResult)
      c.clock.step()
      // 总覆盖限制：9 条是抽查而非穷举，sub/sll/lb/sb/beq/csrrw 等未在此逐条验译码。
      // 译码对不等于执行对：立即数扩展、ALU 运算、访存时序分别由其它测试/整机程序覆盖。

    }
  }
}
