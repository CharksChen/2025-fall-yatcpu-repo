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

/*
文件头说明（lab1 与 lab2 共用同一份，本文件两处内容完全相同）
角色：算术逻辑单元，CPU 的“计算器”。纯组合逻辑：没有寄存器、没有时钟参与，
  输入一变、输出立刻跟着变（同一拍内算完）。它只负责算，不负责决定算什么——
  “算什么”由 ALUControl 根据指令编码决定，操作数由 Execute 选好送进来。
输入输出：输入 func（运算种类枚举）、op1、op2（各 32 位操作数）；
  输出 result（32 位结果）。大白话：给它两个数和一个运算名，它吐出结果。
与邻居的连接：Execute 实例化 ALU 和 ALUControl，把 ALUControl 的 alu_funct 接到
  func，把选好的操作数（寄存器值/PC/立即数）接到 op1/op2，result 作为
  mem_alu_result 送往 MemoryAccess（作访存地址）和 WriteBack（作写回数据）。
验收可能问：
  问：ALU 里为什么没有乘除法？答：本实验只实现 RV32I 基本运算，M 扩展乘除未做；
      枚举里也没有 mul/div，遇到乘除指令会被 ALUControl 误译（见 ALUControl 说明）。
  问：移位量为什么只取 op2 的低 5 位？答：32 位数最多移 31 位，5 位正好表示
      0 到 31，RISC-V 规定移位量取低 5 位，高位忽略。
  问：slt 和 sltu 区别？答：slt 按有符号数比较（asSInt），sltu 按无符号数比较；
      同样两个 32 位模式，最高位为 1 时结论可能相反。
  问：sra 和 srl 区别？答：srl 逻辑右移高位补 0，sra 算术右移高位补符号位，
      负数右移后仍是负数。
*/

// 包声明：本文件属于 riscv.core 包，CPU 的核心模块都在这个包里。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、Input、Output、UInt、switch/is 等来自这里。
import chisel3._
// 导入 ChiselEnum：下面定义运算种类枚举要用。ChiselEnum 是 Chisel 的硬件枚举，
// 每个枚举值对应一个确定的二进制编码，能直接当信号在模块间传递。
import chisel3.experimental.ChiselEnum
// 导入 Chisel 工具库：本文件其实没直接用到 util 里的东西（switch/is 在核心库），
// 属于框架留下的多余导入，删不删不影响功能；被问到就如实说。
import chisel3.util._
// 导入 riscv 包的 Parameters：下面端口位宽要用 Parameters.DataWidth（32.W）。
// 本文件在 riscv.core 子包里，引用父包的 Parameters 需要显式 import。
import riscv.Parameters

// 定义枚举对象 ALUFunctions，继承 ChiselEnum：列出 ALU 能做的全部运算种类。
// 它同时是类型：ALUFunctions() 表示“一个运算种类信号”，ALUControl 的输出和
// ALU 的 func 输入都用这个类型，两边类型一致、接错线编译期就能发现。
object ALUFunctions extends ChiselEnum {
  // 一行声明 11 个枚举值，依次是 zero、add、sub、sll、slt、xor、or、and、srl、sra、sltu。
  // ChiselEnum 按声明顺序自动编码：zero=0、add=1、sub=2，依此类推到 sltu=10，
  // 共 11 个值需要 4 位编码（2 的 4 次方=16 大于等于 11）。zero 表示“不运算/结果为 0”，
  // 是默认值；其余对应 RISC-V 的加、减、左移、有符号小于、异或、或、与、逻辑右移、
  // 算术右移、无符号小于。注意没有乘除——M 扩展未实现。
  val zero, add, sub, sll, slt, xor, or, and, srl, sra, sltu = Value
// ALUFunctions 枚举定义结束。
}

// 定义类 ALU 继承 Module：Module 是 Chisel 的硬件模块基类，自带隐含的 clock 和 reset
// 端口；但本模块纯组合逻辑，实际不用时钟和复位。
class ALU extends Module {
  // 声明模块接口 io：IO(...) 把括号里的 Bundle 变成模块的实际端口；val io 是接口的名字，
  // 后面用 io.func、io.op1 等访问各端口。new Bundle 后面跟大括号是匿名 Bundle 定义。
  val io = IO(new Bundle {
    // 输入端口 func，类型是 ALUFunctions 枚举（4 位编码）：告诉 ALU 这次做哪种运算，
    // 由 ALUControl 产生。注意它不是普通 UInt，而是枚举类型，switch 里只能和枚举值比较。
    val func = Input(ALUFunctions())

    // 输入端口 op1，32 位无符号：第一个操作数。Execute 负责选来源——可能是 rs1 寄存器的值，
    // 也可能是 PC（auipc、jal、分支算 PC 加立即数时）。ALU 本身不知道它从哪来。
    val op1 = Input(UInt(Parameters.DataWidth))
    // 输入端口 op2，32 位无符号：第二个操作数。来源可能是 rs2 寄存器的值（R 型指令）
    // 或符号扩展后的立即数（I/L/S/B/J 型指令），同样由 Execute 的多路选择器选好。
    val op2 = Input(UInt(Parameters.DataWidth))

    // 输出端口 result，32 位无符号：运算结果。Execute 把它转接为 mem_alu_result，
    // 既可能作访存地址（lw/sw 的 rs1 加立即数），也可能作写回 rd 的数据。
    val result = Output(UInt(Parameters.DataWidth))
  // 接口 Bundle 定义结束，IO 声明结束。
  })

  // 先给 result 一个默认值 0。Chisel 组合逻辑的铁律：每个输出在所有情况下都必须有驱动，
  // 否则编译报错（或综合出锁存器）。先赋默认值、再在 switch 里按情况覆盖，是标准写法：
  // Chisel 里同一信号多次赋值，后写的覆盖先写的（带条件时相当于多路选择器的优先级）。
  // 所以 func=zero 或未列出的情况，结果保持 0。0.U 是 Chisel 的无符号字面量 0。
  io.result := 0.U
  // switch(io.func)：按运算种类多路选择，相当于 Verilog 的 case 语句。
  // 每个 is(...) 分支对应一种运算；因为前面已给默认值，这里不必写全所有枚举值。
  switch(io.func) {
    // 分支：func 是 add（加法）时执行下一行。add 覆盖 add、addi，也覆盖所有借 ALU 算地址的
    // 指令（lw/sw 算 rs1 加立即数、auipc/jal/分支算 PC 加立即数、lui 算 0 加立即数）。
    is(ALUFunctions.add) {
      // result = op1 加 op2。32 位无符号加法，溢出自动截断只留低 32 位（模 2 的 32 次方），
      // RISC-V 的 add 本来就不报溢出异常，所以直接加即可；有符号加法位模式与无符号相同。
      io.result := io.op1 + io.op2
    // add 分支结束。
    }
    // 分支：func 是 sub（减法）时执行下一行。R 型 sub 指令用它（funct7 第 5 位为 1 时）。
    is(ALUFunctions.sub) {
      // result = op1 减 op2，同样按 32 位截断。硬件上减法就是加补码，Chisel 的减号直接生成减法器。
      // 注意 I 型没有 subi，立即数减法用 addi 加负立即数实现，所以 sub 只来自 R 型。
      io.result := io.op1 - io.op2
    // sub 分支结束。
    }
    // 分支：func 是 sll（逻辑左移）时执行下一行，对应 sll、slli 指令。
    is(ALUFunctions.sll) {
      // result = op1 左移 op2 的低 5 位。op2(4, 0) 是位切片，取 op2 的 [4:0] 共 5 位作移位量：
      // 32 位数移位量只需 0 到 31，5 位足够，RISC-V 规定高位忽略。左移低位补 0、高位丢弃；
      // 左移 n 位等价于乘以 2 的 n 次方（不溢出时）。移位量来自寄存器（sll）或立即数低 5 位（slli），
      // 到 ALU 这里统一只看 op2 低 5 位。
      io.result := io.op1 << io.op2(4, 0)
    // sll 分支结束。
    }
    // 分支：func 是 slt（有符号小于置 1）时执行下一行，对应 slt、slti 指令。
    is(ALUFunctions.slt) {
      // result = (op1 按有符号数是否小于 op2)，成立得 1、不成立得 0。
      // asSInt 把同样的 32 位模式重新解释为有符号数（最高位是符号位），不改变位模式本身；
      // 比较结果是 Bool（1 位），赋给 32 位的 result 时自动零扩展成 0 或 1。
      // 例：op1=0xFFFFFFFF 按有符号是负 1，小于 op2=1，结果为 1。
      io.result := io.op1.asSInt < io.op2.asSInt
    // slt 分支结束。
    }
    // 分支：func 是 xor（按位异或）时执行下一行，对应 xor、xori 指令。
    is(ALUFunctions.xor) {
      // result = op1 异或 op2：逐位比较，两位不同得 1、相同得 0。符号是单个脱字符。
      // 常用于翻转某些位、清零（自己异或自己得 0）等。
      io.result := io.op1 ^ io.op2
    // xor 分支结束。
    }
    // 分支：func 是 or（按位或）时执行下一行，对应 or、ori 指令。
    is(ALUFunctions.or) {
      // result = op1 或 op2：逐位或，任一位为 1 结果该位为 1。符号是单个竖线（不是逻辑或的双竖线）。
      // 常用于把某些位置 1。
      io.result := io.op1 | io.op2
    // or 分支结束。
    }
    // 分支：func 是 and（按位与）时执行下一行，对应 and、andi 指令。
    is(ALUFunctions.and) {
      // result = op1 与 op2：逐位与，两位都为 1 结果该位才为 1。符号是单个与号。
      // 常用于掩码取位，如 andi 取低若干位。
      io.result := io.op1 & io.op2
    // and 分支结束。
    }
    // 分支：func 是 srl（逻辑右移）时执行下一行，对应 srl、srli 指令。
    is(ALUFunctions.srl) {
      // result = op1 逻辑右移 op2 低 5 位：高位补 0。op1 是 UInt，右移默认就是逻辑右移。
      // 适用于无符号数除以 2 的 n 次方。移位量只取低 5 位的理由同 sll。
      io.result := io.op1 >> io.op2(4, 0)
    // srl 分支结束。
    }
    // 分支：func 是 sra（算术右移）时执行下一行，对应 sra、srai 指令。
    is(ALUFunctions.sra) {
      // result = op1 算术右移 op2 低 5 位：先 asSInt 把 op1 解释为有符号数，
      // 有符号数的右移是算术右移、高位补符号位（负数补 1、正数补 0），移完再 asUInt
      // 转回无符号位模式赋给 result。括号保证先移位再转换。例：0x80000000 算术右移 1 位
      // 得 0xC0000000，而逻辑右移得 0x40000000——这是验收最爱问的区别。
      // 注意：移位量 op2(4, 0) 仍是无符号切片，不参与符号解释。
      io.result := (io.op1.asSInt >> io.op2(4, 0)).asUInt
    // sra 分支结束。
    }
    // 分支：func 是 sltu（无符号小于置 1）时执行下一行，对应 sltu、sltiu 指令。
    is(ALUFunctions.sltu) {
      // result = (op1 按无符号数是否小于 op2)，成立得 1、不成立得 0。
      // op1、op2 本来就是 UInt，直接比较即无符号比较，不需要转换；Bool 结果零扩展到 32 位。
      // 与 slt 对比：op1=0xFFFFFFFF 按无符号是很大的正数，不小于 1，结果为 0，与 slt 相反。
      io.result := io.op1 < io.op2
    // sltu 分支结束。
    }
  // switch 结束。没有写 is(zero) 分支：func=zero 时不进任何分支，result 保持第 36 行的
  // 默认值 0，这正是 zero 的语义。枚举值只有这 11 个，全部情况都已覆盖。
  }

// ALU 类定义结束，文件结束。整个模块无寄存器、无状态，纯组合逻辑。
}
