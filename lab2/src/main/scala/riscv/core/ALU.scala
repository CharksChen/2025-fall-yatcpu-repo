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
ALU：纯组合逻辑，按 func 对 op1、op2 做一种运算，输出 result。
func 由 ALUControl 依 opcode/funct3/funct7 译出；操作数选寄存器、立即数还是 PC
由 Execute 决定，本模块只管算。
接口：func 选运算，op1/op2 是已选好的操作数，result 当拍组合输出。
邻居：上游 Execute 负责选操作数（寄存器/立即数/PC），ALUControl 负责译 func；
下游结果去 MEM（作访存地址）、WB（写回 rd）或作跳转目标的计算基础。
无寄存器、无状态：输入一变输出立刻变，时钟沿只影响别处的寄存器。
验收问：分支、load 为什么也要过 ALU？
答：它们借 add 算 PC+偏移或基址+偏移，复用加法器，省一套地址加法电路。
*/
package riscv.core

import chisel3._
import chisel3.experimental.ChiselEnum
import chisel3.util._
import riscv.Parameters

// 运算种类枚举：ChiselEnum 让 func 是强类型信号而非裸数字，
// 写错运算名编译期就能发现；zero 表示不运算、输出 0（如 CSR/fence 指令）。
object ALUFunctions extends ChiselEnum {
  val zero, add, sub, sll, slt, xor, or, and, srl, sra, sltu = Value
}

// 模块本体只有一张 switch 真值表；十种运算并行算好、由 func 选一路输出，
// 这是组合逻辑的典型形态，面积换速度，单周期内必须算完。
class ALU extends Module {
  val io = IO(new Bundle {
    val func = Input(ALUFunctions())

    val op1 = Input(UInt(Parameters.DataWidth))
    val op2 = Input(UInt(Parameters.DataWidth))

    val result = Output(UInt(Parameters.DataWidth))
  })

  // Chisel 要求每个输出在所有路径上都有驱动：先给默认值再 switch 覆盖，
  // 否则会生成锁存器或编译报错；这也是全工程“先默认、后覆盖”的写法由来。
  // 默认输出 0，switch 命中时覆盖；func=zero 时即保持 0。
  io.result := 0.U
  switch(io.func) {
    // 加/减不区分有无符号：补码下加减法位模式相同，溢出直接截断到 32 位，
    // RISC-V 本身也不对整数溢出抛异常，所以这里不做溢出检测。
    is(ALUFunctions.add) {
      io.result := io.op1 + io.op2
    }
    is(ALUFunctions.sub) {
      io.result := io.op1 - io.op2
    }
    // 左移低位补 0；移位量只取低 5 位，因为 32 位数移 32 位以上无意义，
    // 规范也规定只看 rs2/立即数的低 5 位（shamt 字段就是 5 位）。
    is(ALUFunctions.sll) {
      io.result := io.op1 << io.op2(4, 0) // 移位量只取低 5 位（0~31）
    }
    // slt 是有符号小于：先 asSInt 按补码解释再比较，结果 Bool 扩展成 0/1
    // 写回 rd；分支的 blt/bge 在 Execute 里用同样的有符号比较。
    is(ALUFunctions.slt) {
      io.result := io.op1.asSInt < io.op2.asSInt // 有符号比较，Bool 结果零扩展为 0/1
    }
    // xor/or/and 是逐位逻辑运算，常用于掩码置位/清位/取反；
    // CSR 的 csrrs/csrrc 概念上同理，但那条通路在 Execute 里单独实现。
    is(ALUFunctions.xor) {
      io.result := io.op1 ^ io.op2
    }
    is(ALUFunctions.or) {
      io.result := io.op1 | io.op2
    }
    is(ALUFunctions.and) {
      io.result := io.op1 & io.op2
    }
    // 逻辑右移高位补 0，适合无符号数；与下面 sra 的区别只在高位补什么。
    is(ALUFunctions.srl) {
      io.result := io.op1 >> io.op2(4, 0)
    }
    // 算术右移高位补符号位，负数右移后仍是负数（相当于除以 2 的幂向下取整）；
    // asSInt 让 Chisel 知道要按有符号移，最后 asUInt 转回统一的 32 位输出。
    is(ALUFunctions.sra) {
      io.result := (io.op1.asSInt >> io.op2(4, 0)).asUInt // 算术右移，高位补符号位（srl 补 0）
    }
    // 无符号小于：同样的位模式，解释不同结论就不同，如 0xFFFFFFFF
    // 有符号是 -1（小于 1），无符号是最大值（大于 1），验收常拿这个区分。
    is(ALUFunctions.sltu) {
      io.result := io.op1 < io.op2 // 无符号比较，与 slt 的区别仅在是否按有符号解释
    }
  }

}
