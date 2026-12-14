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
整机测试将ROM、RAM与CPU相连，观察执行结果。SimpleTrapTest专门验证：main配置中断→注入外设请求→中断处理程序写内存→mret返回。
*/
// 策略：前三个用例与 lab1 整机测试相同（fib/quicksort/sb），第四个 SimpleTrapTest 是 lab2 新增。
// 黑盒验证：CPU 真跑 .asmbin 程序，测试只在关键时刻注入中断、最后查内存/CSR 终态。
// 【验收重点】SimpleTrapTest 证明的是 main 配置→中断注入→handler 改内存→mret 返回的闭环。
package riscv.singlecycle

import board.basys3.BootStates
import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import peripheral.{InstructionROM, Memory, ROMLoader}
import riscv.core.{CPU, CSRRegister, ProgramCounter}
import riscv.{Parameters, TestAnnotations}

import java.nio.{ByteBuffer, ByteOrder}


// 测试顶层：加载指定asmbin程序，并把CPU接上内存。
// exeFilename 选程序；调试口比 lab1 多了 CSR 读口与 PC 观察口，interrupt_flag 是中断注入入口。
// mem/regs/csr 三个调试读口都是旁路观察，不参与程序执行。
class TestTopModule(exeFilename: String) extends Module {
  val io = IO(new Bundle {
    val mem_debug_read_address = Input(UInt(Parameters.AddrWidth))
    val regs_debug_read_address = Input(UInt(Parameters.PhysicalRegisterAddrWidth))
    val csr_regs_debug_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val interrupt_flag = Input(UInt(Parameters.InterruptFlagWidth))


    val regs_debug_read_data = Output(UInt(Parameters.DataWidth))
    val mem_debug_read_data = Output(UInt(Parameters.DataWidth))
    val csr_regs_debug_read_data = Output(UInt(Parameters.DataWidth))
    val pc_debug_read = Output(UInt(Parameters.AddrWidth));
  // interrupt_flag 由测试 poke 模拟外设请求：1=定时中断（与 InterruptCode.Timer0 编码一致）。
  })

  // ROMLoader 先把程序从 ROM 搬进内存，搬完（load_finished）CPU 才开始取指。
  val mem = Module(new Memory(8192))
  val instruction_rom = Module(new InstructionROM(exeFilename))
  val rom_loader = Module(new ROMLoader(instruction_rom.capacity))
  // Memory(8192) 为 8KB 主存；ROM 装镜像，ROMLoader 搬到 EntryAddress 后 CPU 才取指。
  // capacity 告诉加载器搬运长度；load_finished 是“程序就绪”信号。

  rom_loader.io.rom_data := instruction_rom.io.data
  rom_loader.io.load_address := Parameters.EntryAddress
  instruction_rom.io.address := rom_loader.io.rom_address

  // CPU 时钟四分频：计数 0~3 循环，仅计数为 0 的那拍 tick。
  // CPU 四分频：默认时钟 4 拍 CPU 走 1 拍，给同步内存留稳定时间；单周期指一个 CPU 拍一条指令。
  // 因此下面 step(1000) 约等于 250 个 CPU 拍，估算程序进度时要除以 4。
  val CPU_clkdiv = RegInit(UInt(2.W), 0.U)
  val CPU_tick = Wire(Bool())
  val CPU_next = Wire(UInt(2.W))
  CPU_next := Mux(CPU_clkdiv === 3.U, 0.U, CPU_clkdiv + 1.U)
  CPU_tick := CPU_clkdiv === 0.U
  CPU_clkdiv := CPU_next

  withClock(CPU_tick.asClock) {
    val cpu = Module(new CPU)
    // instruction_valid 接 load_finished：搬运未完 CPU 不取指，避免执行半成品程序。
    // interrupt_flag 直通 CPU 内部 CLINT；测试 poke 的请求会与当前指令/CSR 状态一起被裁决。
    cpu.io.instruction_valid := rom_loader.io.load_finished
    mem.io.instruction_address := cpu.io.instruction_address
    cpu.io.instruction := mem.io.instruction
    cpu.io.interrupt_flag := io.interrupt_flag

    // 内存 bundle 单接口仲裁：搬运期归加载器、执行期归 CPU，另一方读数据给 0 防多驱动。
    // 这与 lab1 顶层相同，lab2 新增的只是中断与 CSR 调试通路。
    when(!rom_loader.io.load_finished) {
      rom_loader.io.bundle <> mem.io.bundle
      cpu.io.memory_bundle.read_data := 0.U
    }.otherwise {
      rom_loader.io.bundle.read_data := 0.U
      cpu.io.memory_bundle <> mem.io.bundle
    }

    // 寄存器/CSR 调试读地址透传进 CPU，读数据透传出来；PC 观察口直接接指令地址。
    cpu.io.regs_debug_read_address := io.regs_debug_read_address
    cpu.io.csr_regs_debug_read_address := io.csr_regs_debug_read_address
    io.regs_debug_read_data := cpu.io.regs_debug_read_data
    io.csr_regs_debug_read_data := cpu.io.csr_regs_debug_read_data
    io.pc_debug_read := cpu.io.instruction_address
  }

  mem.io.debug_read_address := io.mem_debug_read_address
  io.mem_debug_read_data := mem.io.debug_read_data
}


// 整机跑 fibonacci.asmbin，内存 0x4 处应得 fib(10)=55。
// 刺激：跑 fibonacci.asmbin 约 5 万拍（约 1.25 万 CPU 拍）；期望内存地址 4 为 fib(10)=55。
// 证明：带 CSR/CLINT 的 CPU 仍能正确跑递归程序，新增模块不破坏原有数据通路。
// 限制：只查终态 55，不查中间调用与寄存器；中断全程未注入（flag 保持默认 0）。
class FibonacciTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU with CSR and CLINT"
  it should "calculate recursively fibonacci(10)" in {
    test(new TestTopModule("fibonacci.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }

      c.io.mem_debug_read_address.poke(4.U)
      c.clock.step()
      c.io.mem_debug_read_data.expect(55.U)
    }
  }
}

// 整机跑 quicksort.asmbin，内存 0x4 起 10 个字应排成 0..9。
// 刺激：跑 quicksort.asmbin 约 5 万拍；期望地址 4..40 十个字依次为 0..9（步进 4 为字长）。
// 证明：比较分支、数组寻址、load/store 交换在 lab2 CPU 上仍协同正确。
// 每读一个字 step 一拍等同步内存读稳定；只验升序终态，不验过程与负数/大数组。
class QuicksortTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU with CSR and CLINT"
  it should "quicksort 10 numbers" in {
    test(new TestTopModule("quicksort.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 50) {
        c.clock.step(1000)
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      for (i <- 1 to 10) {
        c.io.mem_debug_read_address.poke((4 * i).U)
        c.clock.step()
        c.io.mem_debug_read_data.expect((i - 1).U)
      }
    }
  }
}

// 整机跑 sb.asmbin，验证字节存取：x5=0xDEADBEEF，x6 取低字节 0xEF，x1=0x15EF。
// 刺激：跑 sb.asmbin 500 拍后读 x5/x6/x1；期望 0xDEADBEEF / 0xEF / 0x15EF。
// 证明：sb 字节选通与 lb/lbu 扩展正确；0xEF 得零扩展结果而非符号扩展的 0xFFFFFFEF。
// 寄存器调试读异步，poke 地址后直接 expect；未覆盖 sh/lh 半字与内存逐字节检查。
class ByteAccessTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU with CSR and CLINT"
  it should "store and load single byte" in {
    test(new TestTopModule("sb.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 500) {
        c.clock.step()
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      c.io.regs_debug_read_address.poke(5.U)
      c.io.regs_debug_read_data.expect(0xDEADBEEFL.U)
      c.io.regs_debug_read_address.poke(6.U)
      c.io.regs_debug_read_data.expect(0xEF.U)
      c.io.regs_debug_read_address.poke(1.U)
      c.io.regs_debug_read_data.expect(0x15EF.U)
    }
  }
}

// 验证的不是单一模块，而是从CPU执行到CLINT响应的完整路径。
// 刺激分三幕：先让 main 跑 1000 拍完成配置，再 poke 中断请求，最后等 handler 跑完查终态。
// 期望：内存 0x4 先被 main 写成 0xDEADBEEF，进 trap 后被 handler 改写为 0x2022。
// 同时查 mstatus=0x1888（mret 已恢复 MIE）与 mcause=0x80000007（定时中断）。
// 【验收重点】0x4 的值变化是 handler 真执行过的证据，比只看 CSR 更能证明跳转成功。
class SimpleTrapTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Single Cycle CPU with CSR and CLINT"
  it should "jump to trap handler and then return" in {
    test(new TestTopModule("simpletest.asmbin")).withAnnotations(TestAnnotations.annos) { c =>
      for (i <- 1 to 1000) {
        c.clock.step()
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      // 1000 拍约 250 CPU 拍：够 main 写好 mtvec/mstatus 并把 0xDEADBEEF 存入 0x4。
      // 先确认 main 阶段完成再注入中断，否则分不清失败在配置还是在响应。
      c.io.mem_debug_read_address.poke(4.U)
      c.clock.step()
      // 主程序先写地址0x4为0xDEADBEEF，证明正常执行阶段完成。
      c.io.mem_debug_read_data.expect(0xDEADBEEFL.U)
      // 外部请求模拟定时中断；发送后测试会清除请求。
      // flag=1 保持 5 拍（约 1 个 CPU 拍多）确保 CLINT 采样到，再清 0 模拟请求被外设撤销。
      // 若一直保持 1，mret 恢复 MIE 后会立刻再次进 trap，终态就查不准了。
      // 这里注入的是模拟请求而非真 Timer 信号；Timer 本身只在 TimerTest 测 MMIO 写。
      c.io.interrupt_flag.poke(0x1.U)
      c.clock.step(5)
      c.io.interrupt_flag.poke(0.U)
      for (i <- 1 to 1000) {
        c.clock.step()
        c.io.mem_debug_read_address.poke((i * 4).U) // Avoid timeout
      }
      // 再等 1000 拍让 handler 执行、改内存并 mret 返回；时间给足但不精确卡拍。
      // CSR 调试读异步：poke 地址后直接 expect，不需 step（与内存读不同）。
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MSTATUS)
      c.io.csr_regs_debug_read_data.expect(0x1888.U) // mret 后 MIE 已恢复
      c.io.csr_regs_debug_read_address.poke(CSRRegister.MCAUSE)
      c.io.csr_regs_debug_read_data.expect(0x80000007L.U) // 最高位=异步中断，7=定时器中断
      c.io.mem_debug_read_address.poke(0x4.U)
      c.clock.step()
      // trap_handler已执行并将内存0x4改写为0x2022。
      c.io.mem_debug_read_data.expect(0x2022L.U)
      // 三个终态互相印证：内存改了=handler 跑过，mcause 对=原因记录对，mstatus 对=已返回。
      // 限制：未查 mepc 返回地址、未测外部中断/ecall 的整机路径，也未用真 Timer 触发。
    }
  }
}
