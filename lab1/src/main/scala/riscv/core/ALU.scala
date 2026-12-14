// Copyright 2021 Howard Lau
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

// ALU：纯组合逻辑，按 func 对 op1/op2 做一种运算并输出 result。
// 做哪种运算由 ALUControl 决定，操作数来源由 Execute 的选择信号决定；
// 本模块不保存状态，也不判断跳转（分支比较在 Execute 里做）。
// 输入：func（运算种类，来自 ALUControl）、op1/op2（32 位操作数，Execute 选好）；
// 输出：result（32 位结果），去向有三：写回候选、访存地址、跳转目标的等价值。
// 为什么分支比较不放这里：比较的是 rs1/rs2 原值，而 ALU 的操作数可能已被
// 换成 PC/立即数，所以 Execute 拿寄存器原值单独比较，ALU 只负责算。
// 无溢出/进位标志输出：RISC-V 不设条件码寄存器，溢出直接回绕、不陷阱。
// 【问答】问：ALU 是组合逻辑还是时序逻辑？答：纯组合，输入变、结果同周期变，
// 没有寄存器；单周期 CPU 靠这一点在一拍内完成运算并送往访存/写回。

package riscv.core

import chisel3._
import chisel3.experimental.ChiselEnum
import chisel3.util._
import riscv.Parameters

// 运算功能枚举；zero 是默认/无效功能，result 输出 0
// ChiselEnum 让枚举值成为硬件信号：每个名字自动分配一个编码，
// ALUControl 输出、ALU 输入都用同一类型，写错名字在编译期就被拦下。
// zero 排第一是刻意的：它是默认值/无效功能，switch 未命中时 result=0。
// 运算清单对应 RV32I 的 R/I 型运算：加减、左移、比较、逻辑、两种右移。
object ALUFunctions extends ChiselEnum {
  val zero, add, sub, sll, slt, xor, or, and, srl, sra, sltu = Value
}

// 端口：func 决定运算，op1/op2 是已选好的操作数（来源选择不在本模块）。
class ALU extends Module {
  val io = IO(new Bundle {
    // func 的位宽由枚举成员数自动推导，外部只需按名字赋值。
    val func = Input(ALUFunctions())

    // 两个操作数都是 32 位无符号线；有符号语义只在 slt/sra 处临时按 SInt 解释，
    // 硬件里存的始终是同一串比特，有无符号只是比较/移位时的看法不同。
    val op1 = Input(UInt(Parameters.DataWidth))
    val op2 = Input(UInt(Parameters.DataWidth))

    // 结果截断到 32 位：加减溢出自然回绕（模 2^32），符合 RISC-V 定义。
    val result = Output(UInt(Parameters.DataWidth))
  })

  // switch/is 是 Chisel 的条件赋值语法，综合成多路选择器（Mux 树），
  // 不是软件的顺序执行：所有分支是并行硬件，func 选中哪路哪路通。
  // 默认值先行，switch 命中时覆盖（Chisel 后赋值优先）
  io.result := 0.U
  switch(io.func) {
    // add：普通加法。地址计算（load/store/jalr/auipc 等）也复用它，见 ALUControl。
    is(ALUFunctions.add) {
      io.result := io.op1 + io.op2
    }
    // sub：减法，只有 R 型 sub 用（I 型没有 subi，减立即数靠 addi 负数）。
    is(ALUFunctions.sub) {
      io.result := io.op1 - io.op2
    }
    // sll：逻辑左移，低位补 0。移位量只取 op2 低 5 位，因为 32 位数移 32 位
    // 以上结果恒为 0，规范定义移位量按低 5 位（0~31）取模，硬件照此实现。
    is(ALUFunctions.sll) {
      io.result := io.op1 << io.op2(4, 0) // 移位量只取低 5 位（0~31）
    }
    // 比较结果是 1 位 Bool，赋给 32 位 result 时自动零扩展，得到整数 0 或 1，
    // 这正是 slt/sltu 指令要写回 rd 的值，不需要再手动 Cat 补零。
    // slt 有符号比较、sltu 无符号比较；Bool 结果零扩展成 0/1
    is(ALUFunctions.slt) {
      io.result := io.op1.asSInt < io.op2.asSInt
    }
    // xor/or/and：按位逻辑运算，每一位独立，不产生进位。
    is(ALUFunctions.xor) {
      io.result := io.op1 ^ io.op2
    }
    is(ALUFunctions.or) {
      io.result := io.op1 | io.op2
    }
    is(ALUFunctions.and) {
      io.result := io.op1 & io.op2
    }
    // srl：逻辑右移，高位补 0，适合无符号数；移位量同样只取低 5 位。
    is(ALUFunctions.srl) {
      io.result := io.op1 >> io.op2(4, 0)
    }
    // sra 算术右移补符号位（转 SInt 再转回），srl 逻辑右移补 0
    is(ALUFunctions.sra) {
      io.result := (io.op1.asSInt >> io.op2(4, 0)).asUInt
    }
    // sltu：无符号比较，op1/op2 本就是 UInt，直接用 < 即按无符号解释。
    // 与 slt 的唯一差别就是是否转 SInt，同一对比特两种结论可能相反。
    is(ALUFunctions.sltu) {
      io.result := io.op1 < io.op2
    }
  }

}
