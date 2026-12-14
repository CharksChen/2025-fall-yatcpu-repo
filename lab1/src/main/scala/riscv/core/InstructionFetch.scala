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

// 取指阶段：维护 PC 寄存器，输出 instruction_address（=PC）去取指令，
// 把读回的 instruction_read_data 透传给译码；下一拍 PC 由 Execute 的
// 跳转反馈（jump_flag_id/jump_address_id）与 instruction_valid 共同决定。
// 输入：Execute 的跳转反馈、外部读回的指令与有效信号；
// 输出：instruction_address（当前 PC，送外部取指）、instruction（送译码）。
// 本模块是全机少数有状态的模块之一：PC 寄存器是它的全部状态，
// 其余都是组合透传。单周期下没有流水线冲刷/停顿逻辑，逻辑很简洁。
// 信号名里的 _id 是历史命名（原指译码阶段反馈），实际反馈来自 Execute，
// 因为跳转条件要等寄存器数据比较完才能定，译码阶段还判断不了。
// 【问答】问：PC 为什么复位到 0x1000 而不是 0？答：入口地址由
// Parameters.EntryAddress 定义，测试程序装载在 0x1000，复位后从那里取指。

package riscv.core

import chisel3._
import riscv.Parameters

// ProgramCounter 只是给入口地址起个语义化的名字，值仍来自 Parameters，
// 改入口只改 Parameters 一处，这里自动跟随。
// 入口地址别名，取自 Parameters.EntryAddress（0x1000）
object ProgramCounter {
  val EntryAddress = Parameters.EntryAddress
}



// 端口：上半输入（跳转反馈+指令回读），下半输出（PC+透传指令）。
class InstructionFetch extends Module {
  val io = IO(new Bundle {
    // jump_flag_id 为真表示本周期指令要跳转，jump_address_id 是目标地址；
    // 两者由 Execute 同周期算出，在时钟边沿被 PC 采样。
    // instruction_valid 是外部握手：假表示指令未就绪，PC 冻结等待。
    val jump_flag_id = Input(Bool())
    val jump_address_id = Input(UInt(Parameters.AddrWidth))
    val instruction_read_data = Input(UInt(Parameters.DataWidth))
    val instruction_valid = Input(Bool())

    // instruction_address 恒等于 PC 寄存器当前值，组合输出、无延迟；
    // instruction 是透传或 NOP，取决于 instruction_valid，见下方 when。
    val instruction_address = Output(UInt(Parameters.AddrWidth))
    val instruction = Output(UInt(Parameters.InstructionWidth))
  })
  // RegInit 是带复位初值的寄存器：复位时 PC=入口地址，之后每拍按
  // 下面的 when 逻辑更新。PC 是 32 位字节地址，指令按 4 字节对齐。
  // pc 是本模块唯一寄存器，复位到入口地址 0x1000
  val pc = RegInit(ProgramCounter.EntryAddress)

  // when/otherwise 是 Chisel 的条件赋值：综合成选择器决定 PC 下一值，
  // 不是软件分支——两条路径的硬件都在，valid 信号选哪条生效。
  when(io.instruction_valid) {
    // 透传意味着译码同周期就拿到指令，取指不额外占用一个周期；
    // 前提是外部指令内存能同周期返回数据（组合读或已预取）。
    // 指令有效时直接透传读回的指令（组合逻辑）
    io.instruction := io.instruction_read_data
    // lab1(InstructionFetch)
    // 下面是 lab1 要求补全的部分：决定下一拍 PC 是多少。
    // PC 是取指模块里唯一的寄存器（状态单元），只有它需要跨周期保存；
    // 跳转目标由 Execute 模块在同一周期内用组合逻辑算出，经 jump_flag /
    // jump_address 反馈回来，所以本拍就能决定下一拍的 PC，不用多等一个周期。
    // 【重点】补全的是下一拍 PC 的二选一，这就是单周期 CPU 的取指决策：
    // 跳转标志为真（jal/jalr 或分支成立）时 PC 直接装入目标地址，
    // 否则 PC+4 顺序执行下一条（定长 4 字节、字节寻址，所以加 4 不是加 1）。
    // 为什么反馈同周期可用：Execute 的比较是组合逻辑，本周期指令的
    // 跳转结论在时钟边沿前已稳定，PC 在边沿采样它，不需要多等一拍，
    // 也没有流水线里的分支延迟槽/预测问题——这是单周期的简化之处。
    // 【问答】问：分支不成立时 PC 怎么走？答：jump_flag 为假，走 PC+4，
    // 目标地址算出来了但不被采用，对执行无任何影响。
    // 【重点】lab1 补全：决定下一拍 PC——跳转则取 Execute 算出的目标地址，
    // 否则 PC+4（指令定长 4 字节、字节寻址）；反馈同周期到达，不多等一拍。
    when(io.jump_flag_id) {
     pc := io.jump_address_id
     }.otherwise {
     pc := pc + 4.U

     }  

    //空白处只需决定指令有效时下一个pc是多少,因为无效时保持原来的pc不变，只用关注变化就行

    /*如果要求跳转：
          下一拍 PC = 跳转地址
      否则：
          下一拍 PC = 当前 PC + 4   
          
   */

    // la1(InstructionFetch) end



  // 指令无效分支：整机等外部存储就绪，期间不能让译码执行垃圾数据。
  }.otherwise{
    // pc:=pc 是显式保持：其实不赋值寄存器也会保持，写出来是表明意图——
    // 冻结 PC 使 instruction_address 不变，外部继续按同一地址供指令。
    // 同时注入 NOP 而不是把无效数据透传：NOP 不写寄存器、不访存、不跳转，
    // 译码/执行照常运转也无副作用；若透传随机数据可能误写寄存器或误跳。
    // 0x00000013 即 addi x0,x0,0，写 x0 被寄存器堆忽略，是标准空操作。
    pc := pc // 指令无效：PC 不动，等 instruction_valid
    io.instruction := 0x00000013.U // NOP（addi x0,x0,0），让译码收到无害指令
  }
  // PC 持续输出：外部指令内存据此读指令，地址只在时钟边沿变化。
  io.instruction_address := pc
}
