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
文件头说明（lab2 版，与 lab1 的区别：多了中断陷入跳转，优先级最高）
角色：取指模块，保管 PC 寄存器（复位值 0x1000），每拍发 PC 取指令，
  并决定下一拍 PC：中断陷入或 mret 返回最优先，其次普通跳转，最后顺序加 4。
输入输出：输入 jump_flag_id、jump_address_id（Execute 的普通跳转请求与目标，
  名字带 _id 但实际来自 Execute）、interrupt_assert（1 位，CLINT 的陷入/返回命令）、
  interrupt_handler_address（32 位，CLINT 给的陷入目标：进中断是 mtvec、mret 是 mepc）、
  instruction_read_data（32 位，读回指令）、instruction_valid（1 位，有效标志）；
  输出 instruction_address（当前 PC）、instruction（当前指令）。
与邻居的连接：普通跳转反馈来自 Execute；陷入命令来自 CLINT（它审查外设请求、
  ecall/ebreak、mret 后产生）；PC 送外界内存取指，指令送译码、执行和 CLINT。
  优先级为什么中断最高：陷入是硬件强制改道，即使本拍指令想跳转，也要先去处理
  中断，返回地址 mepc 由 CLINT 按“本拍指令正常执行完的下一 PC”保存，不会丢。
验收可能问：
  问：interrupt_assert 和 interrupt_flag 区别？答：flag 是外设请求（对外接口），
      assert 是 CLINT 审查后（看 mstatus.MIE 等）发给取指的改道命令。
  问：中断和普通跳转同拍发生听谁的？答：听中断的，when-elsewhen 顺序决定优先级，
      interrupt_assert 写在最前面；普通跳转目标被 CLINT 存进 mepc，mret 后继续。
  问：mret 时 interrupt_handler_address 是什么？答：是 mepc（返回地址），
      CLINT 把进中断选 mtvec、返回选 mepc 统一成这一个信号，取指模块不用区分。
  问：指令无效时中断会不会被响应？答：不会，本模块先看 instruction_valid，
      无效时 PC 保持、输出 NOP，陷入改道要等指令有效那一拍。
*/

/*
IF维护PC。若instruction_valid有效：中断跳转优先级最高，其次普通jal/branch，最后PC+4；PC是RegInit寄存器，时钟边沿更新。
*/
// 包声明：riscv.core 包。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、Input、Output、UInt、Bool、RegInit、when 来自这里。
import chisel3._
// 导入 riscv 包的 Parameters：端口位宽和入口地址要用它。
import riscv.Parameters

// 定义单例对象 ProgramCounter：给 PC 入口地址起个语义化别名，不生成硬件。
object ProgramCounter {
  // 入口地址等于 Parameters.EntryAddress，即 0x1000，与程序装载地址一致。
  val EntryAddress = Parameters.EntryAddress
// ProgramCounter 对象定义结束。
}

// 定义类 InstructionFetch 继承 Module：取指模块，含 PC 寄存器这一个状态单元。
class InstructionFetch extends Module {
  // 声明接口 io：IO 把匿名 Bundle 变成模块端口。
  val io = IO(new Bundle {
    // 输入 jump_flag_id，1 位：普通跳转请求，实际来自 Execute 的 if_jump_flag
    // （jal、jalr 恒为 1，分支条件成立为 1）。名字里的 _id 是框架命名，不代表来自译码。
    val jump_flag_id = Input(Bool())
    // 输入 jump_address_id，32 位：普通跳转目标，来自 Execute 的 if_jump_address：
    // jal 和分支是 PC 加立即数，jalr 是 rs1 加立即数。每拍都算好，flag 决定用不用。
    val jump_address_id = Input(UInt(Parameters.AddrWidth))
    // 输入 instruction_read_data，32 位：外界内存按当前 PC 读回的指令机器码。
    val instruction_read_data = Input(UInt(Parameters.DataWidth))
    // 输入 interrupt_assert，1 位（lab2 新增）：CLINT 的改道命令。为 1 表示下一拍 PC
    // 要去 interrupt_handler_address，情形有三种：接纳硬件中断、ecall/ebreak 陷入、
    // mret 返回。它优先级高于普通跳转。
    val interrupt_assert = Input(Bool())
    // 输入 interrupt_handler_address，32 位（lab2 新增）：改道目标地址，CLINT 给出：
    // 陷入时是 mtvec（中断处理程序入口），mret 时是 mepc（被打断处的返回地址）。
    // 取指模块不区分情形，assert 为 1 就装这个地址。
    val interrupt_handler_address = Input(UInt(Parameters.AddrWidth))
    // 输入 instruction_valid，1 位：读回指令是否有效；无效时 PC 保持、输出 NOP，
    // 连中断改道也一并推迟到有效那一拍。
    val instruction_valid = Input(Bool())

    // 输出 instruction_address，32 位：当前 PC，送外界内存取指，也送 Execute、WriteBack、CLINT。
    val instruction_address = Output(UInt(Parameters.AddrWidth))
    // 输出 instruction，32 位：当前指令，送译码、执行和 CLINT（CLINT 要识别 ecall/mret）。
    val instruction = Output(UInt(Parameters.InstructionWidth))

  // 接口定义结束。
  })
  // （原注释扩写）下面定义 PC 寄存器，复位值是入口地址 0x1000。
  // 复位PC为程序入口0x1000；寄存器值在时钟沿更新。
  // PC 寄存器：RegInit(入口地址) 创建带复位值的 32 位寄存器。复位后 PC 等于 0x1000；
  // 本拍赋的值下个时钟沿才生效，本拍读到的始终是旧 PC，这是寄存器与组合逻辑的根本区别。
  val pc = RegInit(ProgramCounter.EntryAddress)

  // （原注释扩写）外层判断：指令有效才推进 PC，见下一行 when。
  // 只有指令有效才推进PC；指令ROM未准备好时保持原PC。
  // when(instruction_valid)：指令有效时执行下面整块（决定下一拍 PC 并输出真实指令）；
  // 无效走最下面的 otherwise。when 生成带使能的硬件，不是软件跳转。
  when(io.instruction_valid) {
    // （原注释扩写）内层第一优先级：CLINT 要求改道时覆盖普通 PC 选择。
    // CLINT要求trap或mret跳转时覆盖普通PC选择。
    // when(interrupt_assert)：陷入或 mret 返回时走这个分支。它写在最前面，
    // 在 when-elsewhen-otherwise 链里优先级最高——Chisel 中靠前的条件先命中，
    // 这正是“中断优先于普通跳转”的实现方式。
    when(io.interrupt_assert){
      // 下一拍 PC 等于 CLINT 给的改道目标（陷入去 mtvec、返回去 mepc）。
      // 本拍指令仍照常执行完（它的下一 PC 已被 CLINT 存入 mepc），时钟沿后才改道。
      pc := io.interrupt_handler_address
    // （原注释扩写）没陷入时才看普通跳转，见下一行 elsewhen。
    // 未发生trap时才采用EX提供的普通分支/跳转地址。
    // elsewhen(jump_flag_id)：没陷入、但 Execute 要求普通跳转时走这个分支。
    // elsewhen 相当于 else if，优先级低于前面的 when、高于最后的 otherwise。
    }.elsewhen(io.jump_flag_id){
      // 下一拍 PC 等于普通跳转目标 jump_address_id（jal/分支为 PC 加立即数，jalr 为 rs1 加立即数）。
      pc := io.jump_address_id
    // otherwise：既不陷入也不跳转，顺序执行，走下一行。
    }.otherwise {
      // 下一拍 PC 等于当前 PC 加 4：字节寻址、指令定长 4 字节，下一条指令地址加 4。
      // 右边读寄存器旧值、左边写下一拍值，隔着时钟沿，不构成组合环。
      pc := pc + 4.U
    // 内层三级优先级选择结束：陷入目标、普通跳转目标、PC 加 4 三选一。
    }
    // （原注释扩写）当前指令输出与下一拍 PC 是两回事，见下一行。
    // 本拍用于执行的指令来自外部指令存储器，不能将下一拍PC与当前指令混淆。
    // 当前指令等于外界读回的数据：组合直通、本拍立即生效，供译码执行；
    // 而上面决定的 PC 新值要下一拍才生效，不要把两者混淆。
    io.instruction := io.instruction_read_data
  // 外层 otherwise：instruction_valid 为 0 时执行下面两行。
  }.otherwise{
    // PC 保持不变，原地等待指令有效；此时普通跳转和中断改道都不响应。
    // 显式写 pc := pc 是把旧值写回，意图清楚且保证寄存器输入有驱动。
    pc := pc
    // 指令输出 NOP 编码 0x00000013（addi x0, x0, 0）：无副作用的合法指令占位，
    // 避免译码器拿到乱编码产生写寄存器、写内存等副作用。
    io.instruction := 0x00000013.U
  // 外层 when-otherwise 结束：所有情况下 pc 和 instruction 都有赋值。
  }
  // 把 PC 当前值输出为取指地址：无条件组合连接，PC 一更新外界立刻按新地址取指。
  io.instruction_address := pc
// InstructionFetch 类定义结束，文件结束。
}
