// Copyright 2022 hrpccs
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
先配置mstatus/mtvec，再注入中断/环境指令；检查interrupt_assert、跳转入口、mepc、mcause、mstatus；最后mret恢复执行。
*/
// 策略：不用真 CPU 跑程序，而是用测试台直接 poke 指令/PC/中断标志，驱动真实 CLINT+CSR。
// 两个用例：硬件中断（定时/外部、顺序/跳转、mret、同拍关 MIE）与环境指令（ecall/ebreak）。
// 时序主线：interrupt_assert/handler_address 是组合输出，poke 后立刻 expect；
// mepc/mcause/mstatus 是寄存器状态，要 step 一拍提交后才能从调试口读到新值。
// 【验收重点】CLINT 决定“跳不跳、跳哪、保存什么”，CSR 只负责存；两者经 csr_bundle 直连。
package riscv.singlecycle

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import riscv.{Parameters, TestAnnotations}
import riscv.core.{ALUOp1Source, ALUOp2Source, CLINT, CSR, CSRRegister, InstructionDecode, InstructionsNop, InstructionsRet, InstructionsEnv}
import riscv.core.InterruptCode

// 用人为输入模拟CPU，直接互连真实CLINT和CSR模块。
// 测试台把 CPU 的角色拆成可 poke 的输入：指令、PC、跳转结果、中断标志、CSR 写口。
// 输出只引出 CLINT 的 assert/handler 与 CSR 读/调试读，足够核对 trap 全过程。
// csr_regs_write_address 同时接 CSR 的写地址与读地址：写哪个就顺带读哪个，简化接线。
// 调试读口独立选址，读 mepc/mcause/mstatus 不干扰正在进行的写操作。
class CLINTCSRTestTopModule extends Module {
  val io = IO( new Bundle{
    val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val csr_regs_write_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val csr_regs_write_data = Input(UInt(Parameters.DataWidth))
    val csr_regs_write_enable = Input(Bool())
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))
    val instruction = Input(UInt(Parameters.DataWidth))
    val instruction_address = Input(UInt(Parameters.AddrWidth))

    val jump_flag = Input(Bool())
    val jump_address = Input(UInt(Parameters.AddrWidth))

    val interrupt_assert = Output(Bool())
    val interrupt_handler_address = Output(UInt(Parameters.DataWidth))
    // interrupt_assert=1 表示下个 PC 要被 handler_address 覆盖（进 trap 或 mret 返回都用它）。
    // handler_address 进 trap 时是 mtvec，mret 时是 mepc，同名信号两种含义，靠场景区分。
    val csr_regs_read_data = Output(UInt(Parameters.DataWidth))
    val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
  })
  val csr_regs = Module(new CSR)
  val clint = Module(new CLINT)

  clint.io.instruction := io.instruction
  clint.io.instruction_address := io.instruction_address
  clint.io.interrupt_flag := io.interrupt_flag
  clint.io.jump_flag := io.jump_flag
  clint.io.jump_address := io.jump_address

  io.interrupt_handler_address := clint.io.interrupt_handler_address
  io.interrupt_assert := clint.io.interrupt_assert
  io.csr_regs_read_data := csr_regs.io.reg_read_data
  csr_regs.io.reg_write_address_id := io.csr_regs_write_address
  csr_regs.io.debug_reg_read_address := io.csr_regs_debug_read_address
  csr_regs.io.reg_write_data_ex := io.csr_regs_write_data
  csr_regs.io.reg_write_enable_id := io.csr_regs_write_enable
  csr_regs.io.reg_read_address_id := io.csr_regs_write_address
  io.csr_regs_debug_read_data := csr_regs.io.debug_reg_read_data

  // CLINT 输入全部来自测试台 poke，模拟 CPU 当拍的指令/PC/跳转/外设请求。
  // CSR 普通写口也来自测试台，模拟 csrw 等指令写 CSR；CLINT 写走 direct bundle 专用通路。
  // 【验收重点】两条写通路并存：普通写与 CLINT 直写同拍冲突时谁优先，由 CSR 模块决定（见同拍关 MIE）。
  csr_regs.io.clint_access_bundle <> clint.io.csr_bundle

}

class CLINTCSRTest extends AnyFlatSpec with ChiselScalatestTester{
  behavior of "CLINTCSRTest of Single Cycle CPU"
  // 硬件中断测试：顺序指令、跳转指令、mret、同拍关闭MIE。
  // 刺激链：先配置 mtvec/mstatus，再依次注入定时中断、mret、外部中断、mret、同拍关 MIE。
  // 期望链：每次查 assert/handler（组合）+ mepc/mcause/mstatus（寄存器终态）。
  // 证明：进 trap 保存返回点与原因、清 MIE 防嵌套，mret 跳回并恢复 MIE，关 MIE 能屏蔽中断。
  // 限制：不跑真 handler 程序，step(25) 只是等待；handler 里做什么不在本用例范围。
  it should "handle external interrupt" in {
    test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c =>

      // 配置：mtvec=中断入口 0x1144，mstatus=0x1888（MIE=1、MPIE=1）。
      // 先把所有输入置安全初值并 step 一拍：无跳转、无 CSR 写、无中断，避免上电未定态干扰。
      // mtvec=0x1144 是任意选定的 trap 入口（低两位为 0，Direct 模式整字作入口）。
      // mstatus=0x1888：MIE(bit3)=1 允许中断，MPIE(bit7)=1，MPP(bit12:11)=11 表示 M 模式。
      // 每个 CSR 写都要 step 一拍才落盘；写完撤销 write_enable，防止后续误写。
      c.io.jump_flag.poke(false.B)
      c.io.csr_regs_write_enable.poke(false.B)
      c.io.interrupt_flag.poke(0.U)
      c.clock.step()
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MTVEC)
      c.io.csr_regs_write_data.poke(0x1144L.U)
      c.clock.step()
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1888L.U)
      c.clock.step()
      c.io.csr_regs_write_enable.poke(false.B)


      // PC=0x1900顺序执行，按实验要求保存下一PC=0x1904。
      // handle interrupt when not jumping
      // 刺激：PC=0x1900 执行 nop（顺序执行），interrupt_flag=Timer0(编码 1) 模拟定时器请求。
      // 期望（组合）：assert=1、handler=mtvec=0x1144，说明 CLINT 当拍就决定改道去 handler。
      // step 一拍提交 CSR：mepc=0x1904（下一条指令，返回后从这里继续，不重复执行 nop）。
      // 【验收重点】mepc 存 PC+4 而非 PC：硬件中断在指令边界响应，当前指令已完成。
      // 读 CSR 前先把 flag 清为 None，否则 CLINT 会持续要求进 trap、反复覆盖保存值。
      c.io.jump_flag.poke(false.B)
      c.io.instruction_address.poke(0x1900L.U)
      c.io.instruction.poke(InstructionsNop.nop)
      c.io.interrupt_flag.poke(InterruptCode.Timer0)
      
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1144L.U)
      c.clock.step()
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x1904L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x80000007L.U) // 最高位=异步中断，7=定时器中断
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U) // 进中断后 MIE 清 0、MPIE 保留，0x1888→0x1880
      // mcause=0x80000007：最高位 1 表示异步中断，低位 7 是机器定时中断原因码。
      // mstatus 0x1888→0x1880：MIE 清 0 防 handler 被同级中断打断，MPIE 保存原 MIE 供 mret 恢复。

      c.clock.step(25)

      // mret跳回mepc，并通过MPIE恢复MIE。
      // mret from interrupt handler
      // step(25) 是模拟 handler 执行的等待：期间指令仍是 nop、无新中断，状态应保持。
      // 刺激：poke mret 指令；期望 assert=1、handler=mepc=0x1904，即借同一改道机制跳回。
      // step 提交后 mstatus 回到 0x1888：MIE 由 MPIE 恢复为 1，MPIE 本身保持不变（教学实现）。
      // 【验收重点】mret 不是普通跳转：它同时改 PC 和恢复中断使能，两件事缺一不可。
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1904L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U) // mret 用 MPIE 恢复 MIE，回到 0x1888

      // 跳转指令遇中断时，返回点是跳转目标0x1990而不是PC+4。
      // handle interrupt when jumping
      // 刺激：jump_flag=1、目标 0x1990，同时 flag=2 模拟外部中断；指令输入仍是上一段的 mret。
      // 期望：assert=1、handler=0x1144——硬件中断优先级高于 mret，不会先返回再进 trap。
      // mepc=0x1990 而非 PC+4：当前指令本就要跳走，返回点应是它原本的目的地。
      // 【验收重点】这是最易问的点：mepc 存“下一条本应执行的地址”，跳转时就是 jump_address。
      // mcause=0x8000000B：最高位异步 + 原因码 11（机器外部中断），与定时中断的 7 区分。
      c.io.jump_flag.poke(true.B)
      c.io.jump_address.poke(0x1990L.U)
      c.io.interrupt_flag.poke(2.U)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1144L.U)
      c.clock.step()
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x1990L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x8000000BL.U) // 最高位=异步中断，11=外部中断
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U)

      c.clock.step(25)

      // mret from interrupt handler
      // 再次 poke mret：期望 handler=mepc=0x1990，跳回跳转目标处继续，mstatus 恢复 0x1888。
      // 随后把指令换回 nop，避免下一段同拍关 MIE 时 mret 干扰判断。
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x1990L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U)
      c.io.instruction.poke(InstructionsNop.nop)

      // 同拍关闭MIE，CLINT应观察有效新状态，不能响应中断。
      // don't handle interrupt under certain situation
      // 刺激：同拍写 mstatus=0x1880（清 MIE）并注入 flag=1 定时中断请求。
      // 期望：assert=0——CLINT 看到的应是写后的有效 MIE=0，而不是寄存器里的旧值 1。
      // 【验收重点】这验的是 CSR 写通路与 CLINT 读通路的同拍旁路/优先级，是本用例最细的时序点。
      // 若这里 assert=1，说明关中断指令与中断响应竞态，软件关中断不可靠。
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1880L.U)
      c.io.interrupt_flag.poke(1.U)
      c.io.interrupt_assert.expect(false.B)
    }
  }



  // ecall与ebreak是同步trap，mcause最高位不标记异步中断。
  // 刺激：配置同前（顺序换成先 mstatus 后 mtvec），再依次 poke ecall、mret、ebreak。
  // 期望：两者都进 mtvec 入口，但 mcause 最高位为 0（同步异常），原因码分别为 11 与 3。
  // 证明：CLINT 能区分异步中断与同步 trap，并给出不同原因码；mret 同样能从 ecall 返回。
  // 限制：未测 ecall 时 MIE=0 的情形——同步异常不应被 MIE 屏蔽，本用例没验这一点。
  it should "handle environmental instructions" in {
    test(new CLINTCSRTestTopModule).withAnnotations(TestAnnotations.annos) { c =>
      val interrupt_entry = 0x1144L.U
      // interrupt_entry 把 0x1144 抽成变量，后面多处 expect 共用，避免魔法数写错一处。
      // 配置顺序与用例1相反，顺带证明 mtvec/mstatus 谁先写不影响最终状态。

      c.io.jump_flag.poke(false.B)
      c.io.csr_regs_write_enable.poke(true.B)
      c.io.csr_regs_write_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_write_data.poke(0x1888L.U)  // write mstatus MIE = 1, MPIE = 1
      c.clock.step()
      c.io.csr_regs_write_address.poke(CSRRegister.MTVEC)
      c.io.csr_regs_write_data.poke(interrupt_entry)  // write mtvec to 0x1144
      c.clock.step()
      c.io.csr_regs_write_enable.poke(false.B)

      // 教学测试期待ecall的mepc=PC+4，与标准RISC-V通常保存触发指令地址不同。
      // ecall
      // 刺激：PC=0x2000 执行 ecall，interrupt_flag=None——trap 完全由指令本身触发。
      // 这里先 step 再 expect：step 提交 mepc/mcause/mstatus；ecall 输入保持不变，
      // 所以组合输出 assert/handler 在 step 后仍为 1/0x1144，可继续核对。
      // mepc=0x2004 是教学简化：标准 RISC-V 中 ecall 的 mepc 指向 ecall 本身（0x2000）。
      // 【验收重点】老师若按标准追问，要答清这是实验规定，mret 后从下一条继续、不重复 ecall。
      c.io.instruction.poke(InstructionsEnv.ecall)
      c.io.instruction_address.poke(0x2000L.U)
      c.io.interrupt_flag.poke(InterruptCode.None)
      c.clock.step()  // poking ecall instruction at address 0x2000, expect CLINT to handle it

      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(interrupt_entry)

      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x2004L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x0000_000BL.U) // ecall from M-mode
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1880L.U)
      // mcause=11 且最高位 0：M 模式 ecall 的同步异常码，与外部中断 0x8000000B 只差最高位。
      // mstatus 同样清 MIE：进 handler 后防嵌套的规则对同步 trap 一样适用。

      // mret from ecall handler
      // poke mret：期望 handler=mepc=0x2004，step 后 mstatus 恢复 0x1888（MIE 回 1）。
      // 证明 mret 对同步 trap 与异步中断一视同仁：都按 mepc 返回、按 MPIE 恢复。
      // 随后多 step 一拍再测 ebreak，让上一段的 mret 完全落盘、两段状态不串。
      c.io.instruction.poke(InstructionsRet.mret)
      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(0x2004L.U)
      c.clock.step()
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888L.U) 

      // ebreak异常原因码为3，测试期待返回地址0x2008。
      // 刺激：PC=0x2004 执行 ebreak；先 step 提交，再 expect assert/handler 与 CSR。
      // 期望：handler=0x1144，mepc=0x2008（同样是 PC+4 的教学约定），mcause=3（断点）。
      // 与 ecall 对照：入口相同、返回点算法相同，区别只在原因码 3 vs 11。
      // 本段未再 mret 返回，也未查 mstatus；ebreak 的完整往返不如 ecall 验得全。
      // ebreak
      c.clock.step()
      c.io.instruction.poke(InstructionsEnv.ebreak)
      c.io.instruction_address.poke(0x2004L.U)
      c.clock.step()

      c.io.interrupt_assert.expect(true.B)
      c.io.interrupt_handler_address.expect(interrupt_entry)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MEPC)
      c.io.csr_regs_debug_read_data.expect(0x2008L.U)
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x0000_0003L.U) // breakpoint
      // 总覆盖限制：未测中断嵌套、mtvec 向量模式、多中断同时到达的优先级仲裁。
      // 也未测非法指令等其它同步异常；CLINT 的优先级只由“硬件中断压过 mret”间接验到。
    }
  }

}
