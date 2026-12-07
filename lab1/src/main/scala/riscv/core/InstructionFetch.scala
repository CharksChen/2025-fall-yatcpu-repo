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

package riscv.core

import chisel3._
import riscv.Parameters

object ProgramCounter {
  val EntryAddress = Parameters.EntryAddress
}



class InstructionFetch extends Module {//创建一个名为 InstructionFetch 的硬件模块        
  val io = IO(new Bundle {//创建一个名为 io 的接口，类型为 Bundle
    val jump_flag_id = Input(Bool())  //创建一个名为 jump_flag_id 的输入端口，类型为 Bool
    val jump_address_id = Input(UInt(Parameters.AddrWidth))//创建一个名为 jump_address_id 的输入端口，类型为 UInt，宽度为 Parameters.AddrWidth
    val instruction_read_data = Input(UInt(Parameters.DataWidth))//创建一个名为 instruction_read_data 的输入端口，类型为 UInt，宽度为 Parameters.DataWidth
    val instruction_valid = Input(Bool())//创建一个名为 instruction_valid 的输入端口，类型为 Bool

    val instruction_address = Output(UInt(Parameters.AddrWidth))//创建一个名为 instruction_address 的输出端口，类型为 UInt，宽度为 Parameters.AddrWidth
    val instruction = Output(UInt(Parameters.InstructionWidth))//创建一个名为 instruction 的输出端口，类型为 UInt，宽度为 Parameters.InstructionWidth
  })
  val pc = RegInit(ProgramCounter.EntryAddress)     //创建一个寄存器pc，并指定复位值为程序入口地址
  /*  val pc：给这个硬件对象取名为 pc      
          ！注意和var做区分，val 不能重新赋值，var 可以重新赋值
          val 不意味着寄存器里的数值不能变化。 它表示 Scala 中的这个名字绑定不变；所描述的硬件寄存器仍然可以更新。
      RegInit(...)：创建一个寄存器，并指定复位值。
      ProgramCounter.EntryAddress：程序入口地址；当前项目配置为 0x1000

  */

  when(io.instruction_valid) {
    // 取指本身：把内存读回的指令数据直接作为当前指令输出（组合逻辑，立即生效）
    io.instruction := io.instruction_read_data
    // lab1(InstructionFetch)
    // 下面是 lab1 要求补全的部分：决定下一拍 PC 是多少。
    // PC 是取指模块里唯一的寄存器（状态单元），只有它需要跨周期保存；
    // 跳转目标由 Execute 模块在同一周期内用组合逻辑算出，经 jump_flag /
    // jump_address 反馈回来，所以本拍就能决定下一拍的 PC，不用多等一个周期。
    when(io.jump_flag_id) {
     pc := io.jump_address_id // 要求跳转：下一拍 PC = Execute 算出的跳转目标地址
     }.otherwise {
     pc := pc + 4.U // 顺序执行：下一拍 PC = 当前 PC + 4（RV32I 指令定长 32 位、占 4 个字节，字节寻址所以 +4 而不是 +1）

     }  
    //空白处只需决定指令有效时下一个pc是多少,因为无效时保持原来的pc不变，只用关注变化就行

    /*如果要求跳转：
          下一拍 PC = 跳转地址
      否则：
          下一拍 PC = 当前 PC + 4   
          
   */

    // la1(InstructionFetch) end


  }.otherwise{
    pc := pc       //指令无效时保持pc（不取指、不前进，等有效信号再动）
    io.instruction := 0x00000013.U    //将输出的指令设为 0x00000013，这是 RISC-V 中常用的空操作指令 NOP 的机器码。
    // 0x00000013 = addi x0, x0, 0：写 x0、加 0，执行后没有任何副作用。
    // 这样做是为了让译码器收到一条无害指令，不会产生乱控制信号去写寄存器或内存。
  }
  io.instruction_address := pc    //将pc的值作为取值地址输出到io.instruction_address
}
