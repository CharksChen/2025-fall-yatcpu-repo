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
取指模块：维护 PC 寄存器并把外部指令存储器读到的数据送往 ID/EX/CLINT。
PC 下一值优先级：CLINT 的 trap/mret 跳转 > EX 的普通跳转 > PC+4；指令无效时 PC 不动。
接口：入 EX 的跳转结果、CLINT 的 trap/mret 改道命令、指令存储器读数与有效信号；
出当前 PC（instruction_address）与当前指令（instruction）。
邻居：PC 送指令存储器取指，也送 EX/CLINT/WB 用作计算与返回地址基准；
指令字同时送 ID 译码、EX 执行、CLINT 识别 ecall/mret。
本模块唯一的寄存器是 PC：组合逻辑算下一 PC，时钟沿才真正更新，
所以一拍之内“当前指令”与“下一 PC”并存，不要混淆。
验收问：为什么 trap 跳转优先于普通跳转？
答：中断/异常必须先处理，普通分支目标会被存进 mepc，返回后照样执行。
*/
package riscv.core

import chisel3._
import riscv.Parameters

// 入口地址转发一层：PC 初值只认 Parameters.EntryAddress 一个出处，
// 避免取指模块和链接脚本各写一份 0x1000 对不上。
object ProgramCounter {
  val EntryAddress = Parameters.EntryAddress
}

// 取指看似简单，但 PC 下一值的选择是全 CPU 控制流的汇合点：
// 顺序执行、分支跳转、trap 进入、mret 返回四条路在这里排优先级。
class InstructionFetch extends Module {
  val io = IO(new Bundle {
    // jump_flag_id/jump_address_id 名字带 id 是历史遗留，实际由 EX 驱动
    // （分支比较在 EX 做）；interrupt_assert/handler_address 来自 CLINT，
    // handler 地址在 trap 时是 mtvec、mret 时是 mepc，CLINT 已选好。
    // 命名带 _id，但实际接的是 EX 的跳转结果（见 CPU.scala 连线）。
    val jump_flag_id = Input(Bool())
    val jump_address_id = Input(UInt(Parameters.AddrWidth))
    val instruction_read_data = Input(UInt(Parameters.DataWidth))
    val interrupt_assert = Input(Bool())
    val interrupt_handler_address = Input(UInt(Parameters.AddrWidth))
    val instruction_valid = Input(Bool())

    val instruction_address = Output(UInt(Parameters.AddrWidth))
    val instruction = Output(UInt(Parameters.InstructionWidth))

  })
  // RegInit 让 PC 复位到入口地址而非 0；之后每拍按下面的优先级更新，
  // 这是本模块唯一的状态，也是程序“执行到哪”的唯一记录。
  // 复位PC为程序入口0x1000；寄存器值在时钟沿更新。
  val pc = RegInit(ProgramCounter.EntryAddress)

  // instruction_valid 是总闸门：指令存储器没准备好时 PC 冻结、指令喂 NOP，
  // 连 trap 改道也一并推迟，保证不会在没有有效指令时乱跳。
  // 只有指令有效才推进PC；指令ROM未准备好时保持原PC。
  when(io.instruction_valid) {
    // 优先级第一：CLINT 的 interrupt_assert（trap 进 mtvec 或 mret 回 mepc）
    // 覆盖一切普通选择，因为它代表控制流被异常/中断接管。
    // CLINT要求trap或mret跳转时覆盖普通PC选择。
    when(io.interrupt_assert){
      pc := io.interrupt_handler_address
    // 优先级第二：EX 判定分支成立或 jal/jalr 时，下一 PC 取跳转目标；
    // 目标地址已由 EX 算好（PC+偏移或 rs1+偏移），这里只负责选。
    // 未发生trap时才采用EX提供的普通分支/跳转地址。
    }.elsewhen(io.jump_flag_id){
      pc := io.jump_address_id
    // 默认顺序执行：PC+4，因为每条指令固定 4 字节（无压缩指令）。
    }.otherwise {
      pc := pc + 4.U
    }
    // instruction 是组合直通外部读数：本拍 PC 对应的指令本拍就执行完
    // （单周期），下一拍 PC 才换成上面选好的值，两者错开一拍更新。
    // 本拍用于执行的指令来自外部指令存储器，不能将下一拍PC与当前指令混淆。
    io.instruction := io.instruction_read_data
  // 无效时喂 NOP（addi x0,x0,0）而非保持旧指令：NOP 不写寄存器、
  // 不访存、不跳转，是最安全的“空转”，避免旧指令被重复执行一遍。
  }.otherwise{
    pc := pc
    io.instruction := 0x00000013.U // 无效时喂 NOP（addi x0,x0,0），避免误执行旧指令
  }
  // 当前 PC 组合输出给指令存储器和各下游模块；它读的是寄存器现值，
  // 所以本拍所有模块看到的都是同一条指令的地址。
  io.instruction_address := pc
}
