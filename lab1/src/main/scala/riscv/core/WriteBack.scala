// Copyright 2022 Canbin Huang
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
文件头说明（lab1 版）
角色：写回模块，单周期 CPU 的最后一站。纯组合逻辑，本质一个三选一多路选择器：
  按译码给的选择信号，从 ALU 结果、内存读出数据、PC 加 4 三者中挑一个，
  作为要写进 rd 寄存器的数据。它只选数据，不决定写不写、写到哪（那是译码的事）。
输入输出：输入 instruction_address（32 位，当前 PC）、alu_result（32 位，ALU 结果）、
  memory_read_data（32 位，内存读出数据）、regs_write_source（2 位，选择信号）；
  输出 regs_write_data（32 位，选好的写回数据，送寄存器堆写口）。
选择编码（定义在 InstructionDecode.scala 的 RegWriteSource）：0 选 ALU 结果（默认），
  1 选内存数据（load 指令），3 选 PC 加 4（jal、jalr 存返回地址）；
  编码 2 在 lab1 未使用（lab2 里给 CSR 旧值），若出现会落到默认的 ALU 结果。
与邻居的连接：选择信号来自译码的 wb_reg_write_source；ALU 结果来自 Execute；
  内存数据来自 MemoryAccess；PC 来自 InstructionFetch；输出接寄存器堆 write_data。
验收可能问：
  问：jal 为什么写回 PC 加 4？答：jal 要把返回地址存进 rd，函数返回时跳回
      jal 的下一条指令，即 PC 加 4，而不是跳转目标。
  问：load 指令为什么不写回 ALU 结果？答：ALU 算的是访存地址，真正的数据在内存里，
      所以选内存读出数据。
  问：写使能还没等数据算好就产生了，会不会把错数据写进寄存器？答：不会，
      寄存器堆是同步写，时钟沿才真正存入；一拍之内组合逻辑已把正确数据算好摆在
      写口，沿一到存的正是正确值。使能早产生只是信号先稳定，无副作用。
  问：选择信号为什么 2 位？答：要区分 3 种来源（lab2 是 4 种），2 位能编码 4 种。
*/

// 包声明：riscv.core 包，与译码同包，可直接引用 RegWriteSource 编码定义。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、端口方向、UInt 来自这里。
import chisel3._
// 导入 Chisel 工具库：下面用到的 MuxLookup 查表选择器在 chisel3.util 里。
import chisel3.util._
// 导入 riscv 包的 Parameters：端口位宽要用它。
import riscv.Parameters

// 定义类 WriteBack 继承 Module：写回模块，纯组合逻辑、无寄存器。
class WriteBack extends Module {
  // 声明接口 io：IO 把 Bundle 变成模块端口。注意这里写 new Bundle() 带空括号，
  // 与其它文件 new Bundle 不带括号效果相同，都是匿名 Bundle 定义。
  val io = IO(new Bundle() {
    // （扩写原注释）输入 instruction_address，32 位：当前指令地址即 PC，来自取指模块。
    // 这里只用它算 PC 加 4（jal、jalr 的返回地址）。
    val instruction_address = Input(UInt(Parameters.AddrWidth))//当前机器指令的地址,即PC
    // （扩写原注释）输入 alu_result，32 位：Execute 送来的 ALU 结果。
    // 大多数算术指令写回的就是它；load 指令时它是访存地址、不写回。
    val alu_result = Input(UInt(Parameters.DataWidth))//ALU运算结果，供写回模块使用
    // （扩写原注释）输入 memory_read_data，32 位：MemoryAccess 从内存读回并扩展好的数据，
    // load 指令（lw、lb 等）写回它。非 load 指令时这个输入是什么都无所谓，不会被选中。
    val memory_read_data = Input(UInt(Parameters.DataWidth))//从内存读取的数据，供写回模块使用
    // （修正原注释：原注释把编码 2 写成了下一条指令地址，正确编码见下）
    // 输入 regs_write_source，2 位：写回来源选择信号，译码产生。编码：0 等于 ALU 结果，
    // 1 等于内存数据，3 等于 PC 加 4；2 在 lab1 未使用（lab2 给 CSR 旧值）。
    val regs_write_source = Input(UInt(2.W))//寄存器写回数据来源选择信号，0表示来自ALU运算结果，1表示来自内存读取数据，3表示来自下一条指令地址（PC+4）；2在lab1未使用
    // （扩写原注释）输出 regs_write_data，32 位：选好的写回数据，接寄存器堆的 write_data。
    // 它只是数据通路，写不写由译码的 reg_write_enable 决定、写到哪由 rd 地址决定。
    val regs_write_data = Output(UInt(Parameters.DataWidth))//寄存器写回数据，供寄存器堆使用
  // 接口定义结束。
  })


// （原块注释，内容正确）选择逻辑概览：1 选内存、3 选 PC 加 4、其余选 ALU，
// 与下面 MuxLookup 的表一一对应。
/*
选择信号为 1：输出内存读取数据
选择信号为 3：输出当前 PC + 4
其他编码：输出 ALU 结果
*/  
  // 输出赋值：用 MuxLookup 按选择信号查表。MuxLookup(键, 默认值, 键值对表) 是
  // chisel3.util 的查表多路选择器，纯组合；键命中哪行就输出哪行的值，
  // 都不命中就输出默认值。
  io.regs_write_data := MuxLookup(
    // （扩写原注释）查找键：regs_write_source（2 位选择信号）。
    io.regs_write_source,//根据寄存器写回数据来源选择信号选择不同的数据来源
    // （扩写原注释）默认值 alu_result：选择信号为 0（RegWriteSource.ALUResult）时不查表、
    // 直接走默认；未使用的编码 2 若出现也落到这里。算术、lui、auipc 等指令走这条。
    io.alu_result,//默认输出 ALU 运算结果
    // IndexedSeq(...) 装键值对表：左边是选择编码（用 RegWriteSource 的命名常量而非裸数字，
    // 可读且不易写错），右边是该编码下输出的数据。
    IndexedSeq(
      // （扩写原注释）编码 1（Memory）-> memory_read_data：load 指令写回内存读出的数据。
      // 此时 ALU 结果是访存地址，不能写回，所以必须选内存数据。
      RegWriteSource.Memory -> io.memory_read_data,//选择信号为 1：输出内存读取数据
      // （扩写原注释）编码 3（NextInstructionAddress）-> instruction_address 加 4：
      // jal、jalr 把返回地址（下一条指令地址）写进 rd，函数返回时据此跳回。
      // 注意加的是当前 PC 加 4，不是跳转目标地址；4.U 是无符号字面量 4。
      RegWriteSource.NextInstructionAddress -> (io.instruction_address + 4.U)//选择信号为 3：输出当前 PC + 4
    // 键值对表结束。
    )
  // MuxLookup 调用结束，输出赋值完成：三种来源三选一。
  )
// WriteBack 类定义结束，文件结束。
}
