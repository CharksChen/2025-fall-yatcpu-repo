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
poke给输入赋值，expect断言组合输出，clock.step前进一拍。该测试仅检查CSR新值计算，不涉及CSR寄存器真正写入。
*/
// 策略：定向测四种 CSR 写值计算：立即数清位/置位、寄存器直写、置位掩码为 0。
// 刺激：poke 指令机器码 + csr_reg_read_data（旧值）+ reg1_data（rs1 值），expect 新值。
// 【验收重点】Execute 只算新值、不落盘；真正写入 CSR 寄存器堆是 CSR 模块的事，本文件不验。
package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.TestAnnotations
import riscv.core.Execute

// 四个用例依次测 CSRRCI、CSRRSI、CSRRW、CSRRS 算出的 CSR 新值。
// 单个 it 内顺序四段，共用一个 Execute 实例；每段重新 poke 三个输入并 step 分隔。
// expect 在 step 之前：新值是组合输出，输入一变就应算出，不等时钟沿。
class ExecuteTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "CLINTCSRTest of Single Cycle CPU"
  it should "produce correct data for csr write" in {
    test(new Execute).withAnnotations(TestAnnotations.annos) { c =>
      // 机器码实际对应CSRRCI zimm=8：0x1888 & ~8=0x1880，不要误用reg1_data。
      // 字段：csr=0x300(mstatus)，funct3=111(CSRRCI)，zimm=8 放在 rs1 字段位置，不是寄存器编号。
      // 计算：新值=旧值 & ~zimm = 0x1888 & ~8 = 0x1880，即清掉 mstatus 的 MIE 位(bit3)。
      // reg1_data 故意 poke 0x1880 作干扰；若误把 rs1 直写进 CSR，结果也会碰巧对，区分力有限。
      // 语义对应 csrci mstatus,8 关中断使能，是进 trap 时硬件清 MIE 的软件版对照。
      c.io.instruction.poke(0x30047073L.U) // CSRRCI mstatus, 8
      c.io.csr_reg_read_data.poke(0x1888L.U)
      c.io.reg1_data.poke(0x1880L.U)
      c.io.csr_reg_write_data.expect(0x1880.U)
      c.clock.step()
      // CSRRSI zimm=8：0x1880 | 8 = 0x1888。
      // 字段：funct3=110(CSRRSI)，zimm=8；新值=旧值 | zimm = 0x1880 | 8 = 0x1888，置 MIE 位。
      // 与上一段互为逆操作：清位用与非、置位用或，掩码同为 8，方便对照记公式。
      // reg1_data 同样是干扰值 0x1880：若误用 rs1 作掩码，0x1880|0x1880=0x1880≠期望，能被抓出。
      // 语义对应 csrsi mstatus,8 开中断使能。
      c.io.instruction.poke(0x30046073L.U) // CSRRSI mstatus, 8
      c.io.csr_reg_read_data.poke(0x1880L.U)
      c.io.reg1_data.poke(0x1880L.U)
      c.io.csr_reg_write_data.expect(0x1888.U)
      c.clock.step()
      // CSRRW：直接将rs1中的0x1888写为CSR新值。
      // 字段：funct3=001(CSRRW)，rs1=a0(x10)；新值直接等于 reg1_data=0x1888，旧值不参与。
      // csr_reg_read_data poke 0 是为了证明直写不依赖旧值：旧值清零结果仍是 0x1888。
      // 0x1888 的位义：MIE(bit3)=1、MPIE(bit7)=1、MPP(bit12:11)=11(M 模式)，是开中断的典型配置。
      // 语义对应 csrw mstatus,a0 整字覆写，配置 mtvec/mstatus 时用的就是这条。
      c.io.instruction.poke(0x30051073L.U) //csrw mstatus, a0
      c.io.csr_reg_read_data.poke(0.U)
      c.io.reg1_data.poke(0x1888L.U)
      c.io.csr_reg_write_data.expect(0x1888.U)
      c.clock.step()
      // CSRRS rs1=x0：CSR新值公式不改变旧值。
      // 字段：funct3=010(CSRRS)，rs1=x0，rd=a0；这就是 csrr a0,mstatus 的编码。
      // 计算：新值=旧值 | reg1_data = 0x1888 | 0 = 0x1888，掩码为 0 时不改变 CSR。
      // 【验收重点】csrr 是 CSRRS 的特例：靠 rs1=x0 保证只读不写，读出的旧值走写回通路给 rd。
      // 本段只查 csr_reg_write_data，不查写回 a0 的数据；后者由译码/整机路径保证。
      c.io.instruction.poke(0x30002573L.U) //csrr a0, mstatus
      c.io.csr_reg_read_data.poke(0x1888.U)
      c.io.reg1_data.poke(0x0L.U)
      c.io.csr_reg_write_data.expect(0x1888.U)
      c.clock.step()
      // 未覆盖：CSRRC（寄存器清位）、CSRRWI（立即数直写）、非 mstatus 的 CSR 地址译码。
      // 也未验写使能信号：新值算对但使能错，CSR 仍写不进去，那部分在译码/CSR 测试里。
      // 四段主线：新值公式看 funct3 低两位分直写/置位/清位，看 funct3 最高位分立即数/寄存器。
    }
  }
}
