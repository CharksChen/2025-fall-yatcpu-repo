// Copyright 2022 hrpccs
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
Execute（执行级）模块的单元测试，专测 Lab2 新增的 CSR 新值计算：
给定一条 CSR 指令的机器码、CSR 旧值（csr_reg_read_data）和 rs1 寄存器值（reg1_data），
断言 Execute 输出的 csr_reg_write_data（准备写回 CSR 的新值）是否正确。
覆盖 4 种情形：CSRRCI 清位、CSRRSI 置位、CSRRW 整体写入、CSRRS 且 rs1=x0（不变）。
注意它只测组合逻辑的“算新值”，不测 CSR 寄存器真的被写入（那由 CLINTCSRTest/CPUTest 覆盖），
也不测旧值写回 rd（那是 WB 的事）。Execute 是纯组合模块，所以 poke 后不用 step 就能 expect，
每组之间的 clock.step() 只是把用例分隔开、顺便推进仿真，并非等待寄存器更新。
指令字段速记（SYSTEM 指令，opcode=0x73）：[31:20]=CSR 地址，[19:15]=rs1 编号或 5 位立即数
zimm，[14:12]=funct3（001=CSRRW、010=CSRRS、011=CSRRC，最高位为 1 的 101/110/111 是立即数版
CSRRWI/CSRRSI/CSRRCI），[11:7]=rd，[6:0]=opcode。本文件 4 条指令的 CSR 地址都是 0x300=mstatus。
ChiselTest 语义：poke 给输入赋值并保持；expect 立即断言当前组合输出；step 推进一拍。
可能的验收问题：
Q1：zimm=8 为什么对应 mstatus 的 MIE 位？ A：zimm 零扩展后就是数值 8=0b1000，只含 bit3，
而 mstatus 的 bit3 正是 MIE（机器模式全局中断使能），所以置/清它就是开/关中断。
Q2：0x1888 是什么？ A：bit12:11 MPP=11（机器模式）+ bit7 MPIE=1 + bit3 MIE=1，
是 init.S 里 enable_interrupt 写入 mstatus 的值；清掉 MIE 后变成 0x1880。
Q3：为什么 CSRRCI 那组 reg1_data 故意给 0x1880 也不影响结果？ A：立即数版的源操作数取
指令 [19:15] 的 zimm 而不是 rs1 寄存器，Execute 里 funct3(2)=1 时选 zimm，
这组正是用来证明没有误用 reg1_data。
Q4：csrr a0,mstatus 为什么新值还是 0x1888？ A：它实际是 CSRRS a0,mstatus,x0，
新值=旧值|0=旧值；rs1=x0 时按规范本就不应写 CSR，这里公式自然得到不变。
*/
package riscv.singlecycle // 包名：单周期 CPU 测试包

import chisel3._ // Chisel 本体（.U 字面量等）
import chiseltest._ // ChiselTest：test/poke/expect/step
import org.scalatest.flatspec.AnyFlatSpec // ScalaTest FlatSpec 风格
import riscv.TestAnnotations // 测试标注：选 Verilator 后端 + 写 VCD 波形
import riscv.core.Execute // 被测模块：执行级（ALU + CSR 新值计算）

class ExecuteTest extends AnyFlatSpec with ChiselScalatestTester{ // 测试类（注意原代码大括号前没空格，不影响语义）
behavior of "CLINTCSRTest of Single Cycle CPU" // 被测对象描述（原名写的是 CLINTCSRTest，与类名不符，只是报告标签，不影响运行）
it should "produce correct data for csr write" in { // 用例：CSR 写数据（新值）计算正确
test(new Execute).withAnnotations(TestAnnotations.annos) { c => // 单独实例化 Execute（不带 CPU 其余部分），c 为电路句柄
// 机器码实际对应 CSRRCI zimm=8：0x1888 & ~8=0x1880，不要误用 reg1_data（原注释，保留）。
// 拆字段：0x30047073 = CSR 地址 0x300(mstatus)、zimm=01000=8、funct3=111(CSRRCI)、rd=0、opcode=0x73。
c.io.instruction.poke(0x30047073L.U) // 注入指令 CSRRCI x0,mstatus,8：清 mstatus 的 bit3（关全局中断）；L 后缀防 Scala Int 溢出
c.io.csr_reg_read_data.poke(0x1888L.U) // CSR 旧值 = 0x1888（MIE=1、MPIE=1、MPP=11），模拟已开中断的状态
c.io.reg1_data.poke(0x1880L.U) // rs1 数据故意给个“干扰值”0x1880：立即数版应忽略它，若误用会算出 0x1888&~0x1880=0x8 而露馅
c.io.csr_reg_write_data.expect(0x1880.U) // ★断言新值=0x1888 & ~8 = 0x1880：只清掉 MIE(bit3)，其余位不变，证明 CSRRCI 用 zimm 做清位掩码
c.clock.step() // 推进一步分隔用例（组合逻辑本不需要等拍）
// CSRRSI zimm=8：0x1880 | 8 = 0x1888（原注释，保留）。
// 拆字段：0x30046073 = CSR 地址 0x300、zimm=8、funct3=110(CSRRSI)、rd=0、opcode=0x73。
c.io.instruction.poke(0x30046073L.U) // 注入指令 CSRRSI x0,mstatus,8：置 mstatus 的 bit3（开全局中断）
c.io.csr_reg_read_data.poke(0x1880L.U) // CSR 旧值 = 0x1880（MIE=0，其余同上），接续上一组清位后的状态
c.io.reg1_data.poke(0x1880L.U) // rs1 数据同样是干扰值：立即数版只看 zimm=8
c.io.csr_reg_write_data.expect(0x1888.U) // ★断言新值=0x1880 | 8 = 0x1888：只把 MIE 置 1，证明 CSRRSI 用 zimm 做置位掩码
c.clock.step() // 推进一步分隔用例
// CSRRW：直接将 rs1 中的 0x1888 写为 CSR 新值（原注释，保留）。
// 拆字段：0x30051073 = CSR 地址 0x300、rs1=01010=x10(a0)、funct3=001(CSRRW)、rd=0、opcode=0x73。
c.io.instruction.poke(0x30051073L.U) // 注入指令 CSRRW x0,mstatus,a0：把 a0 的值整体写入 mstatus（init.S 开中断就是这么做的）
c.io.csr_reg_read_data.poke(0.U) // CSR 旧值给 0：CSRRW 不看旧值，给什么都不影响新值
c.io.reg1_data.poke(0x1888L.U) // rs1(a0) 的值 = 0x1888，即要写入 mstatus 的完整新值
c.io.csr_reg_write_data.expect(0x1888.U) // ★断言新值=0x1888：寄存器版源操作数取 reg1_data 且整体覆盖，证明 funct3(2)=0 时选寄存器值
c.clock.step() // 推进一步分隔用例
// CSRRS rs1=x0：CSR 新值公式不改变旧值（原注释，保留）。
// 拆字段：0x30002573 = CSR 地址 0x300、rs1=00000=x0、funct3=010(CSRRS)、rd=01010=x10(a0)、opcode=0x73，即伪指令 csrr a0,mstatus。
c.io.instruction.poke(0x30002573L.U) // 注入指令 CSRRS a0,mstatus,x0：只读 mstatus 到 a0，不打算改它
c.io.csr_reg_read_data.poke(0x1888.U) // CSR 旧值 = 0x1888
c.io.reg1_data.poke(0x0L.U) // rs1=x0 的值恒为 0，所以置位掩码为 0
c.io.csr_reg_write_data.expect(0x1888.U) // ★断言新值=0x1888 | 0 = 0x1888：公式自然保持旧值不变（旧值写回 a0 是 WB 的事，本测试不查）
c.clock.step() // 推进一步，收尾
} // test 块结束
} // it 用例结束
} // ExecuteTest 结束
