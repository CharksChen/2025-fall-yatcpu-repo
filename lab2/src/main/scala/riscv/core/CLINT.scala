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
CLINT：纯组合逻辑的中断控制器（无寄存器），不是 Timer。
输入外设请求、当前指令/PC、EX 跳转结果与 CSR 状态；输出是否改道 PC 及要直写的 CSR 值。
与 CSR 经 CSRDirectAccessBundle 相连，状态读入、直写数据送出。
接口：入外设中断请求、当前指令与 PC、EX 的跳转结果、CSR 状态（经直连束）；
出 interrupt_assert（命令 IF 改道）、改道目标地址、以及直写 CSR 的三个新值。
邻居：与 CSR 双向直连（读状态、写回 trap 现场），与 IF 单向（改 PC），
请求来自顶层汇入的 Timer 等外设；它不碰通用寄存器、不碰内存。
纯组合逻辑、无寄存器：当拍看输入、当拍出决定，PC 与 CSR 在时钟沿才更新。
四个 CSR 分工：mstatus 管中断开关，mtvec 存处理程序入口，
mepc 存返回地址，mcause 存陷入原因，处理程序靠它们恢复现场。
验收问：CLINT 为什么不需要寄存器？
答：状态都存在 CSR 里，它只做“这一拍要不要陷入、现场怎么填”的判断。
*/
package riscv.core

import chisel3._
import chisel3.util.{Cat, MuxLookup}
import riscv.Parameters

// InterruptCode 描述“请求向量长什么样”：None=无请求，Timer0=bit0 置位，
// Ret 是预留的返回标记（本实现 mret 靠指令整字匹配识别，不用它）。
// 它与 mcause 编码是两套东西：这里是输入侧约定，mcause 是写给软件看的。
// 输入中断类型编码（教学项目定义），不是mcause的完整编码。
object InterruptCode {
  val None = 0x0.U(8.W)
  val Timer0 = 0x1.U(8.W)
  val Ret = 0xFF.U(8.W)
}

// 预留的中断入口编号常量，本实现未使用：trap 目标统一取 mtvec，
// 不按中断源分发到不同入口，向量化中断不在本 lab 范围内。
object InterruptEntry {
  val Timer0 = 0x4.U(8.W)
}


// CSRDirectAccessBundle 是 CLINT 与 CSR 之间的专用直连通道，
// 绕过普通 CSR 指令通路：trap 发生时硬件要同拍改三个 CSR，
// 靠软件指令来不及，所以给 CLINT 一条直写口，优先级高于普通写。
// Bundle按CLINT视角定义信号方向；CSR侧用Flipped反转方向。
class CSRDirectAccessBundle extends Bundle {
  // 上半是 CSR 送来的当前状态（经前递，含本拍 CSR 指令刚写的新值）：
  // mstatus 看 MIE 开关，mtvec 作 trap 目标，mepc 作 mret 目标，
  // mcause 在 mret/默认分支原样回写、保持不变。
  // 输入CSR有效状态，bit3用于判断全局中断是否允许。
  val mstatus = Input(UInt(Parameters.DataWidth))
  val mepc = Input(UInt(Parameters.DataWidth))
  val mcause = Input(UInt(Parameters.DataWidth))
  val mtvec = Input(UInt(Parameters.DataWidth))

  // 下半是 CLINT 算好的待写新值：三个值每拍都给出（默认等于原值），
  // 是否真正写入由 direct_write_enable 决定，CSR 侧只认这个使能。
  // trap或mret时准备写入的mstatus新值。
  val mstatus_write_data= Output(UInt(Parameters.DataWidth))
  val mepc_write_data= Output(UInt(Parameters.DataWidth))
  val mcause_write_data= Output(UInt(Parameters.DataWidth))

  val direct_write_enable = Output(Bool())
}

// 【重点】本模块是 lab2 学生填写部分：中断/ecall/ebreak/mret 的决策逻辑。
// 核心是一条 when/elsewhen 优先级链，四个分支互斥、每拍至多命中一个。
// Core Local Interrupt Controller
class CLINT extends Module {
  val io = IO(new Bundle {
    // interrupt_flag 是请求向量：非零只说明“有人请求”，接不接纳还要看
    // mstatus.MIE；instruction/instruction_address 是当前指令与其 PC，
    // 用来识别 ecall/ebreak/mret 并计算返回地址。
    // 外设送来的请求；有请求不等于 CPU 一定接纳，还要看 mstatus.MIE。
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))

    val instruction = Input(UInt(Parameters.InstructionWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))

    // jump_flag/jump_address 来自 EX：当前指令若是成立的分支或 jal/jalr，
    // 下一 PC 本应是跳转目标，中断返回地址就必须存这个目标而非 PC+4。
    // 当前指令执行跳转时，硬件中断的返回PC应选跳转目标而非PC+4。
    val jump_flag = Input(Bool())
    val jump_address = Input(UInt(Parameters.AddrWidth))

    // 两个输出给 IF：assert 为真时 IF 下一拍 PC 改取 handler_address；
    // handler 地址 trap 时是 mtvec、mret 时是 mepc，已在本模块选好，
    // IF 不需要知道这次改道的原因。
    val interrupt_handler_address = Output(UInt(Parameters.AddrWidth))
    // 通知IF下个周期选择interrupt_handler_address。
    val interrupt_assert = Output(Bool())

    val csr_bundle = new CSRDirectAccessBundle
  })
  // interrupt_enable 就是 mstatus.MIE（bit3）全局中断开关：
  // 关着时硬件中断请求被挡下（请求保持电平，打开后仍会被接纳）；
  // ecall/ebreak 是同步异常，不受 MIE 影响，执行到就必须陷入。
  // 注意本实现只看 MIE，不逐位检查 mie 寄存器的局部使能。
  // mstatus bit3 = MIE 全局使能；经 CSR 前递，本拍关 MIE 能立刻挡住硬件中断。
  val interrupt_enable = io.csr_bundle.mstatus(3)
  // instruction_address（本地变量，与 io 同名不同物）是“本指令正常执行完
  // 本应去的下一 PC”：跳转成立取目标，否则 PC+4；硬件中断在指令边界
  // 被接纳，返回后应从下一条继续，所以 mepc 存这个值而非当前 PC。
  // 下一 PC：本指令跳转则取跳转目标，否则 PC+4；硬件中断时它就是返回地址。
  val instruction_address = Mux(
    io.jump_flag,
    io.jump_address,
    io.instruction_address + 4.U,
  )
  // 实验留白：分情况考虑硬件中断、ecall/ebreak、mret、默认输出；每条分支需完整驱动输出。实验规定ecall时mepc=PC+4，这是教学简化。
  //lab2(CLINTCSR)
  // 【重点】决策优先级：硬件中断 > ecall/ebreak > mret > 默认无事。
  // 这样排的原因：硬件中断是异步事件、本拍不处理请求还在但会推迟；
  // ecall/mret 是当前指令本身的语义，若同拍有硬件中断且 MIE 开着，
  // 先进中断、返回后再执行这条 ecall/mret，不会丢。
  // 老师可能问：mret 那拍为什么一般不被硬件中断抢占？
  // 答：进 trap 时 MIE 已被清零，处理程序里通常不开 MIE，
  // 所以 mret 时 interrupt_enable 为假，自然落到 mret 分支。
  // 【重点】中断决策，优先级：硬件中断 > ecall/ebreak > mret > 默认。
  // when/elsewhen 自上而下匹配，第一个成立的分支决定全部输出。
  // 分支一：有硬件请求且 MIE 开着，本拍接纳中断、进入 trap。
  // 当前指令本身照常执行完（它的写回/访存不取消），只是下一 PC 改道，
  // 这正是 mepc 存“下一 PC”的原因——返回后从没执行过的指令接着跑。
  when(io.interrupt_flag =/= InterruptCode.None && interrupt_enable) {
    // 现场保存三件事：mepc 记返回地址，mcause 记原因，
    // mstatus 把 MIE 备份到 MPIE 后清零 MIE，防止处理程序被同源中断打断。
    // Cat 拼接逐段看：[31:8] 原样保留，bit7(MPIE) 写入旧 MIE，
    // [6:4] 原样保留，bit3(MIE) 写 0，[2:0] 原样保留——只动两个开关位。
    // 进 trap：mepc←下一 PC，mcause 最高位 1 表中断（7=定时器），
    // mstatus 中 MPIE←MIE、MIE←0，PC 改道 mtvec。
        io.csr_bundle.mstatus_write_data := Cat(
          io.csr_bundle.mstatus(31, 8),
          io.csr_bundle.mstatus(3),
          io.csr_bundle.mstatus(6, 4),
          0.U(1.W),
          io.csr_bundle.mstatus(2, 0)
        )
    // mcause 最高位 1 表示中断（异常为 0），低位是原因编号：
    // bit0 请求（Timer）写 7（机器定时器中断），其他位请求写 11（外部中断），
    // 处理程序读 mcause 就知道是谁触发的。
    io.csr_bundle.mepc_write_data := instruction_address
    io.csr_bundle.mcause_write_data := Mux(io.interrupt_flag(0), 0x80000007L.U, 0x8000000BL.U)
    // direct_write_enable 通知 CSR 同拍提交上面三个新值（优先于普通 CSR 写）；
    // interrupt_assert 通知 IF 下一 PC 改取 mtvec，两件事同拍发生、
    // 时钟沿同时生效，下一拍就从处理程序入口开始执行。
    io.csr_bundle.direct_write_enable := true.B
    io.interrupt_assert := true.B
    io.interrupt_handler_address := io.csr_bundle.mtvec
  }
  // 分支二：当前指令是 ecall/ebreak（整字精确匹配，字段全对才算），
  // 同步陷入处理程序；不受 MIE 影响，因为它不是“请求”而是已发生的事件。
  // 现场保存与硬件中断相同，区别只在 mcause 编码和 mepc 的含义。
  .elsewhen(io.instruction === InstructionsEnv.ebreak || io.instruction === InstructionsEnv.ecall) {
      // mcause 最高位 0 表示异常：ecall 写 11（环境调用），ebreak 写 3（断点）；
      // mepc 存 PC+4 是教学约定（ecall 不跳转，instruction_address 即 PC+4），
      // 标准本应存 ecall 本身地址、由软件决定是否跳过，答题按本实现说。
      // 异常不受 MIE 影响：mcause 最高位 0（11=ecall、3=ebreak），mstatus 处理同上；
      // ecall/ebreak 不跳转，故 mepc=PC+4（教学约定，标准应存 ecall 本身地址）。
        io.csr_bundle.mstatus_write_data := Cat(
        io.csr_bundle.mstatus(31, 8),
        io.csr_bundle.mstatus(3),
        io.csr_bundle.mstatus(6, 4),
        0.U(1.W),
        io.csr_bundle.mstatus(2, 0)
      )
      io.csr_bundle.mepc_write_data := instruction_address
      io.csr_bundle.mcause_write_data := Mux(
        io.instruction === InstructionsEnv.ecall,
        0x0000000BL.U,
        0x00000003L.U
       )
      // 同样直写 CSR 并改道 mtvec：ecall 与硬件中断共用同一处理入口，
      // 处理程序靠 mcause 最高位和编号区分这次是异常还是中断。
      io.csr_bundle.direct_write_enable := true.B
      io.interrupt_assert := true.B
      io.interrupt_handler_address := io.csr_bundle.mtvec
  }
  // 分支三：mret 从处理程序返回。PC 改取 mepc（进 trap 时存的返回地址），
  // mstatus 把 MPIE 恢复回 MIE——进 trap 前开着中断，返回后自动重新打开，
  // 软件不必在返回前手动开 MIE（那会让返回地址还没执行就又被打断）。
  .elsewhen(io.instruction === InstructionsRet.mret) {
      // Cat 逐段看：[31:4] 原样保留（MPIE 在 bit7、包含在这一段里），
      // bit3(MIE) 写入旧 MPIE，[2:0] 原样保留；MPIE 本身保持不变，
      // 这是教学约定、与测试期望一致，标准实现会把 MPIE 置 1，勿混答。
      // mepc/mcause 原样回写等于不改，保留现场供软件事后查看。
    // 返回：PC←mepc、MIE←MPIE；MPIE 本身不变（教学约定，与测试期望一致）。
      io.csr_bundle.mstatus_write_data := Cat(
      io.csr_bundle.mstatus(31, 4),
      io.csr_bundle.mstatus(7),
      io.csr_bundle.mstatus(2, 0)
    )
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause
    // mret 也走直写通路改 mstatus，并借 interrupt_assert 通道改道 PC：
    // assert 在这里不表示“发生了中断”，只表示“PC 不走普通选择”，
    // 目标地址给的是 mepc 而非 mtvec，IF 只管照单执行。
    io.csr_bundle.direct_write_enable := true.B
    io.interrupt_assert := true.B
    io.interrupt_handler_address := io.csr_bundle.mepc
  // 分支四：无事发生。直写使能与改道信号都为假，三个待写值等于原值
  // （即使被误写也不会改坏状态，是防御性写法），PC 走普通选择：
  // 跳转目标或 PC+4。绝大多数拍都走这个分支。
  }.otherwise {
    // 默认：不直写 CSR、不改道 PC。
    io.csr_bundle.mstatus_write_data := io.csr_bundle.mstatus
    io.csr_bundle.mepc_write_data := io.csr_bundle.mepc
    io.csr_bundle.mcause_write_data := io.csr_bundle.mcause
    io.csr_bundle.direct_write_enable := false.B
    io.interrupt_assert := false.B
    io.interrupt_handler_address := 0.U
    
  }
   
}
