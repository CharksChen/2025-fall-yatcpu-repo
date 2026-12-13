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
文件头说明（lab1 版）
角色：取指模块，CPU 的“翻书手”。它保管程序计数器 PC（本模块唯一的寄存器），
  每拍把 PC 作为地址发给外界内存、收回指令，并决定下一拍 PC 指向哪里：
  顺序执行就加 4，跳转就换成 Execute 算出的目标地址。
输入输出：输入 jump_flag_id（1 位，是否跳转）、jump_address_id（32 位，跳转目标）、
  instruction_read_data（32 位，外界按 PC 读回的指令）、instruction_valid（1 位，指令有效）；
  输出 instruction_address（32 位，当前 PC）、instruction（32 位，当前指令）。
  名字里 _id 后缀容易误导：这两个跳转信号实际来自 Execute，不是译码模块 ID，
  CPU.scala 里接的是 ex.io.if_jump_flag 和 ex.io.if_jump_address。
与邻居的连接：instruction_address 经 CPUBundle 送到外界内存取指令；instruction 送给
  InstructionDecode 译码、也送给 Execute；跳转反馈来自 Execute（同一拍组合算出）。
  单周期 CPU 一拍执行完一条指令，所以本拍就能定下下一拍 PC，不需要流水线式的冲刷。
验收可能问：
  问：PC 为什么是寄存器、其它信号为什么不是？答：PC 要跨周期保存“执行到哪了”，
      是状态；指令和跳转信号都是本拍的组合结果，用完即弃。
  问：为什么顺序执行 PC 加 4 不加 1？答：内存按字节寻址，RV32I 指令定长 32 位占
      4 个字节，下一条指令地址就是当前地址加 4。
  问：instruction_valid 为 0 时怎么办？答：PC 保持不变、输出 NOP（0x00000013），
      等内存把指令准备好再前进，避免执行乱指令。
  问：跳转目标地址是谁算的？答：Execute 算：jal 和分支是 PC 加立即数，
      jalr 是 rs1 加立即数；本模块只负责在 flag 为 1 时把目标装进 PC。
*/

// 包声明：riscv.core 包，核心模块都在这里。
package riscv.core

// 导入 Chisel 核心库：Module、IO、Bundle、Input、Output、UInt、Bool、RegInit、when 来自这里。
import chisel3._
// 导入 riscv 包的 Parameters：端口位宽和入口地址要用它。
import riscv.Parameters

// 定义单例对象 ProgramCounter：把 PC 入口地址单独起个名字，语义更清楚；
// 它只是一个常量别名，不生成硬件。
object ProgramCounter {
  // 入口地址取 Parameters.EntryAddress，即 0x1000。集中定义在 Parameters 里，
  // 这里转手引用，保证 PC 复位值与程序装载地址永远一致。
  val EntryAddress = Parameters.EntryAddress
// ProgramCounter 对象定义结束。
}



// （扩写原注释）定义类 InstructionFetch 继承 Module：取指硬件模块。
// Module 自带隐含 clock、reset 端口，PC 寄存器靠它们更新和复位。
class InstructionFetch extends Module {//创建一个名为 InstructionFetch 的硬件模块        
  // （扩写原注释）声明接口 io：IO 把匿名 Bundle 变成模块端口，后面用 io.信号名 访问。
  val io = IO(new Bundle {//创建一个名为 io 的接口，类型为 Bundle
    // （扩写原注释）输入 jump_flag_id，1 位 Bool：本拍指令是否要求跳转。
    // 名字带 _id 但实际来自 Execute 的 if_jump_flag：jal、jalr 恒为 1，分支指令在条件
    // 成立时为 1，其余指令为 0。它决定下一拍 PC 用目标地址还是 PC 加 4。
    val jump_flag_id = Input(Bool())  //创建一个名为 jump_flag_id 的输入端口，类型为 Bool
    // （扩写原注释）输入 jump_address_id，32 位：跳转目标地址，来自 Execute 的 if_jump_address。
    // Execute 的算法：jalr 用 rs1 加立即数，其余跳转用 PC 加立即数。
    // 这个地址每拍都算好了摆在这里，flag 为 0 时只是不用它——地址无条件计算、flag 决定用不用。
    val jump_address_id = Input(UInt(Parameters.AddrWidth))//创建一个名为 jump_address_id 的输入端口，类型为 UInt，宽度为 Parameters.AddrWidth
    // （扩写原注释）输入 instruction_read_data，32 位：外界内存按当前 PC 读回的指令机器码。
    // 本模块不存指令，只负责把 PC 发出去、把读回的指令转交下去。
    val instruction_read_data = Input(UInt(Parameters.DataWidth))//创建一个名为 instruction_read_data 的输入端口，类型为 UInt，宽度为 Parameters.DataWidth
    // （扩写原注释）输入 instruction_valid，1 位：外界告知读回指令是否有效。
    // 无效时（内存还没准备好）PC 不动、输出 NOP，相当于让 CPU 原地等待。
    val instruction_valid = Input(Bool())//创建一个名为 instruction_valid 的输入端口，类型为 Bool

    // （扩写原注释）输出 instruction_address，32 位：当前 PC，送到外界内存作取指地址，
    // 同时也送给 Execute 和 WriteBack（算 PC 加立即数、PC 加 4 返回地址都要用当前 PC）。
    val instruction_address = Output(UInt(Parameters.AddrWidth))//创建一个名为 instruction_address 的输出端口，类型为 UInt，宽度为 Parameters.AddrWidth
    // （扩写原注释）输出 instruction，32 位（InstructionWidth）：当前要执行的指令，
    // 送给译码和执行模块。有效时等于外界读回的数据，无效时是 NOP 编码。
    val instruction = Output(UInt(Parameters.InstructionWidth))//创建一个名为 instruction 的输出端口，类型为 UInt，宽度为 Parameters.InstructionWidth
  // 接口定义结束。
  })
  // （扩写原注释）定义 PC 寄存器：RegInit(初值) 创建一个带复位值的寄存器，
  // 复位时 PC 等于入口地址 0x1000，程序从这里开始执行；位宽由初值决定，是 32 位。
  // 寄存器语义：本拍给 pc 赋的值，要到下一个时钟上升沿才真正成为新的 PC；
  // 本拍读到的 pc 始终是旧值。所以下面 pc := pc 加 4 是“下一拍 PC 等于本拍 PC 加 4”，
  // 不是自己给自己累加出组合环。val 表示 Scala 名字绑定不变，不表示寄存器值不变。
  val pc = RegInit(ProgramCounter.EntryAddress)     //创建一个寄存器pc，并指定复位值为程序入口地址
  /*  val pc：给这个硬件对象取名为 pc      
          ！注意和var做区分，val 不能重新赋值，var 可以重新赋值
          val 不意味着寄存器里的数值不能变化。 它表示 Scala 中的这个名字绑定不变；所描述的硬件寄存器仍然可以更新。
      RegInit(...)：创建一个寄存器，并指定复位值。
      ProgramCounter.EntryAddress：程序入口地址；当前项目配置为 0x1000

  */

  // when(条件) 是 Chisel 的条件赋值语句，相当于 Verilog 的 if：条件成立时执行大括号里的赋值。
  // 这里条件是 instruction_valid：指令有效才推进 PC 并输出真实指令；
  // 无效的情况在下面 otherwise 分支处理。注意 when 不是软件的分支跳转，
  // 它生成的是带使能的硬件电路（多路选择器加寄存器使能）。
  when(io.instruction_valid) {
    // （原注释）取指本身是组合直通，见下一行。
    // 取指本身：把内存读回的指令数据直接作为当前指令输出（组合逻辑，立即生效）
    // 把外界读回的指令直接作为当前指令输出：纯组合连接、无延迟，本拍译码执行的就是它。
    // 注意与 PC 更新的区别：指令输出本拍立即生效，PC 的新值下一拍才生效。
    io.instruction := io.instruction_read_data
    // （原注释）下面是 lab1 补全部分，详见紧接着的重点标记。
    // lab1(InstructionFetch)
    // 【我补全的部分·验收重点】lab1 要求补全的正是下面这个 when-otherwise：决定下一拍 PC。
    // 追问：为什么只需补这里？答：取指模块其余部分（PC 寄存器、指令直通、无效时保持）
    // 框架已给好，唯一留空的是“有效时下一拍 PC 取目标地址还是 PC 加 4”的选择逻辑。
    // 追问：jump_flag_id 是谁产生的？答：Execute 同一拍组合算出：jal、jalr 恒跳，
    // 分支看条件（beq 相等、bne 不等、blt/bge 有符号比较、bltu/bgeu 无符号比较）。
    // 追问：为什么本拍就能决定下一拍 PC、不用多等一拍？答：单周期 CPU 一拍内取指、译码、
    // 执行全部组合完成，跳转信号本拍已稳定，时钟沿一到 PC 就更新为正确值。
    // 下面是 lab1 要求补全的部分：决定下一拍 PC 是多少。
    // PC 是取指模块里唯一的寄存器（状态单元），只有它需要跨周期保存；
    // 跳转目标由 Execute 模块在同一周期内用组合逻辑算出，经 jump_flag /
    // jump_address 反馈回来，所以本拍就能决定下一拍的 PC，不用多等一个周期。
    // 【我补全的部分·验收重点】判断是否跳转：jump_flag_id 为 1 走这个分支。
    // when 的条件是 1 位 Bool 信号；硬件上它就是 PC 寄存器输入端多路选择器的选择信号。
    when(io.jump_flag_id) {
     // 【我补全的部分·验收重点】要求跳转：下一拍 PC 等于 Execute 算出的目标地址 jump_address_id。
     // 追问：目标地址来源？答：jal 和条件分支是当前 PC 加符号扩展后的立即数偏移，
     // jalr 是 rs1 寄存器的值加立即数（间接跳转，函数返回 ret 就是 jalr x0, 0(ra)）。
     // 追问：为什么这里不自己算目标地址？答：算地址需要立即数和寄存器值，那是 Execute 的活；
     // 取指模块只负责保管 PC 和做选择，分工明确。赋值在时钟沿生效，本拍指令照常执行完。
     pc := io.jump_address_id // 要求跳转：下一拍 PC = Execute 算出的跳转目标地址
     // otherwise 是 when 的“否则”分支：jump_flag_id 为 0 时执行下一行。
     // when-otherwise 保证两种情况下 pc 都有赋值，PC 寄存器输入恒有驱动。
     }.otherwise {
     // 【我补全的部分·验收重点】不跳转：下一拍 PC 等于当前 PC 加 4，顺序执行下一条指令。
     // 追问：为什么加 4 不加 1？答：内存字节寻址、指令定长 32 位占 4 字节，
     // 下一条指令的字节地址就是当前地址加 4。4.U 是 Chisel 无符号字面量。
     // 追问：pc := pc 加 4 会不会组合自激？答：不会，右边读的是寄存器当前值，
     // 左边写的是下一拍的值，中间隔着寄存器和时钟沿。
     pc := pc + 4.U // 顺序执行：下一拍 PC = 当前 PC + 4（RV32I 指令定长 32 位、占 4 个字节，字节寻址所以 +4 而不是 +1）

     // 内层 when-otherwise 结束：下一拍 PC 的二选一（目标地址或 PC 加 4）到此决定完毕。
     }  
    // （原注释）补全范围说明：指令无效时保持 PC 的逻辑框架已给，见下面 otherwise。
    //空白处只需决定指令有效时下一个pc是多少,因为无效时保持原来的pc不变，只用关注变化就行

    /*如果要求跳转：
          下一拍 PC = 跳转地址
      否则：
          下一拍 PC = 当前 PC + 4   
          
   */

    // lab1(InstructionFetch) end


  // 外层 when 的 otherwise 分支：instruction_valid 为 0（指令无效）时执行下面两行。
  }.otherwise{
    // （扩写原注释）PC 保持不变：pc := pc 是把当前值再写回去，等于原地等待。
    // 其实寄存器不赋值也会保持旧值，显式写出来是为了让意图清楚、且保证有驱动。
    // 注意此时即使 jump_flag_id 为 1 也不跳转——指令都无效，跳转信号自然不可信。
    pc := pc       //指令无效时保持pc（不取指、不前进，等有效信号再动）
    // （扩写原注释）指令输出设为 0x00000013，即 NOP 的机器码 addi x0, x0, 0。
    // 译码后它写 x0（被寄存器堆丢弃）、不访存、不跳转，执行了等于没执行，
    // 保证等待期间 CPU 不产生任何副作用。为什么不用全 0？全 0 不是合法指令，
    // 译码结果不可控，所以用合法的 NOP 编码占位。
    io.instruction := 0x00000013.U    //将输出的指令设为 0x00000013，这是 RISC-V 中常用的空操作指令 NOP 的机器码。
    // 0x00000013 = addi x0, x0, 0：写 x0、加 0，执行后没有任何副作用。
    // 这样做是为了让译码器收到一条无害指令，不会产生乱控制信号去写寄存器或内存。
  // 外层 when-otherwise 结束：有效与无效两种情况下 pc 和 instruction 都有赋值。
  }
  // （扩写原注释）把 PC 寄存器的当前值输出为 instruction_address：纯组合连接，
  // PC 一更新（时钟沿后），外界内存立刻看到新地址并读回新指令。
  // 这行在 when 之外、无条件执行，所以取指地址永远等于当前 PC。
  io.instruction_address := pc    //将pc的值作为取值地址输出到io.instruction_address
// InstructionFetch 类定义结束，文件结束。
}
