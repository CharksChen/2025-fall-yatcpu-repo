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
 * 文件头说明 · lab2 Verilator 仿真顶层 Top.scala
 * 作用：这是给 Verilator 仿真用的极薄顶层，里面只实例化一个 CPU，不实例化 Memory/UART /Timer；
 *  内存、指令供给、UART 输出拦截都由外部 C++ 仿真程序（verilog/verilator/sim_main.cpp）完成。
 * 顶层引脚：io 直接就是 CPU 的 CPUBundle（见 riscv/CPUBundle.scala），另有 Chisel Module 隐含的 clock 与 reset；
 *  生成 Verilog 后端口形如 clock、reset、io_instruction、io_instruction_address、io_memory_bundle_*、io_deviceSelect 等，
 *  由 C++ 程序逐拍驱动/采样。instruction_address 是 CPU 输出的 PC，instruction 与 instruction_valid 由外部喂入；
 *  memory_bundle 是 CPU 的数据访存口（地址/写数据/写使能/字节选通输出，读数据输入）。
 * 时钟与复位：本文件不分频、不产生时钟；clock/reset 全由仿真程序拨动（sim_main.cpp 先拉高 reset 再释放，逐拍翻转 clock）。
 * 地址映射：CPU 用访存地址最高 3 位作 deviceSelect 并在此引出到顶层，外部程序据此拦截：deviceSelect=2
 *  （0x4000_0000 段）且写使能时把写数据当 UART 字符打印到控制台；其余访问落到 C++ 维护的内存数组。
 *  注意送到顶层的 memory_bundle.address 已被 CPU 清掉最高 3 位，所以外部看到的是段内偏移，靠 deviceSelect 区分设备。
 * 与 lab1 版差异：lab2 的 CPUBundle 多了 CSR 调试口（csr_regs_debug_*）和 32 位 interrupt_flag 中断请求输入，
 *  通用寄存器调试口也改名为 regs_debug_*；本文件把这三组信号一并透传。Timer/UART 本身仍不在此实例化，
 *  中断由外部仿真程序经 interrupt_flag 注入（当前 sim_main.cpp 每拍把它写 0，即仿真时默认不注入中断）。
 * 注意：本文件 import 了 peripheral._ 与 Parameters，但文件内并未直接使用（外设不在此实例化、参数都封装在
 *  CPUBundle 内部），属冗余导入，删掉不影响功能；本次只加注释，未动代码。
 * 可能的验收问题：
 *  Q1：为什么这里没有 Memory/UART/Timer？A：仿真时内存与 UART 由 C++ 程序模拟，Timer 中断也由外部经
 *  interrupt_flag 注入，Top 只暴露 CPU 接口，方便 Verilator 逐拍控制。
 *  Q2：interrupt_flag 是什么、谁决定是否响应？A：它是外设的中断请求位向量（bit0=Timer、bit1=UART 的约定见
 *  板级顶层 Cat 连线）；是否真正陷入由 CPU 内的 CLINT 结合 mstatus 等 CSR 状态决定，请求不等于响应。
 *  Q3：两组 debug 口区别？A：regs_debug_* 读通用寄存器 x0..x31，csr_regs_debug_* 按 12 位 CSR 地址读控制状态寄存器。
 *  Q4：deviceSelect=4 在仿真里意味着什么？A：访存地址在 0x8000_0000 段（Timer 段）；但本顶层没有 Timer 实例，
 *  外部程序若不特殊处理，这次访问只会落到 C++ 内存数组的段内偏移处。
 */

// 包名 board.verilator：与 board/z710、board/basys3 等板级顶层并列，本包是仿真专用顶层。
package board.verilator

import chisel3._  // Chisel 基础库：Module、IO、:= 连接等都在这里。
import chisel3.stage.{ChiselGeneratorAnnotation, ChiselStage}  // Chisel 生成器相关：ChiselStage 负责把 Chisel 设计展开成 Verilog/FIRRTL。
import peripheral._  // 导入外设包，但本文件未直接使用任何外设（仿真顶层不实例化外设），疑似冗余导入。
import riscv.{CPUBundle, Parameters}  // CPUBundle 是顶层 io 的类型；Parameters 本文件未直接引用（参数封装在 CPUBundle 内），疑似冗余导入。
import riscv.core.CPU  // 真正被实例化的 CPU 模块。

// ---- 顶层模块：只包一个 CPU，把 CPU 接口原样引出给 Verilator 的 C++ 仿真程序 ----
class Top extends Module {  // 仿真顶层类，无构造参数；隐含 clock/reset 由仿真程序驱动。
  val io = IO(new CPUBundle)  // io 直接复用 CPU 的接口束：取指口、访存口、deviceSelect、中断输入、两组调试口一并引出。

  // 实例化 CPU 本体（lab2 在 lab1 数据通路上增加了 CSR 与 CLINT，见 riscv/core/CPU.scala）。
  val cpu = Module(new CPU)  // 唯一的实例：CPU。
  cpu.io.regs_debug_read_address := io.regs_debug_read_address  // 通用寄存器调试读地址：外部给寄存器编号（5 位，x0..x31），转发给 CPU 寄存器堆。
  cpu.io.csr_regs_debug_read_address := io.csr_regs_debug_read_address  // CSR 调试读地址：外部给 12 位 CSR 编号，转发给 CPU 的 CSR 寄存器组。
  io.csr_regs_debug_read_data := cpu.io.csr_regs_debug_read_data  // CSR 调试读数据：把读出的 CSR 值送回顶层，供仿真程序检查 mstatus/mepc/mcause 等。
  io.regs_debug_read_data := cpu.io.regs_debug_read_data  // 通用寄存器调试读数据：把读出的寄存器值送回顶层，供仿真程序检查程序结果。

  // 下面把 CPU 的设备选择信号引出：注释原文 intercept UART signals，指外部程序据此拦截 UART 写并打印。
  // intercept UART signals
  io.deviceSelect := cpu.io.deviceSelect  // 引出设备选择（访存地址最高 3 位）：=2 表示 UART 段、=4 表示 Timer 段，其余按内存处理。

  // CPU instruction input is controlled by external codes  // 注释原文：CPU 的指令输入由外部代码控制——即下面三行，指令不来自片上 ROM，而由 C++ 程序按 PC 喂入。
  io.memory_bundle <> cpu.io.memory_bundle  // 双向整束连接访存口：地址/写数据/写使能/字节选通向外，读数据向内，一行接完 RAMBundle 的全部信号。
  io.instruction_address := cpu.io.instruction_address  // 把 CPU 的 PC（取指地址）引出，外部程序据此从内存数组取指令。
  cpu.io.instruction := io.instruction  // 外部取到的指令字喂回 CPU。
  cpu.io.instruction_valid := io.instruction_valid  // 指令有效标志由外部给：为 1 时 CPU 才推进执行，仿真程序通常恒给 1。

  // 中断请求透传：外部（仿真程序或将来接的外设）注入，CPU 内 CLINT 决定是否陷入。
  cpu.io.interrupt_flag := io.interrupt_flag  // 32 位中断请求位向量透传给 CPU（约定 bit0=Timer、bit1=UART）；当前 sim_main.cpp 每拍写 0，不注入中断。
}

// ---- Verilog 生成入口：运行此对象即把上面的 Top 生成为 Verilog，供 Verilator 编译 ----
object VerilogGenerator extends App {  // Scala 应用入口对象，运行它生成 Verilog。
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/verilator"), Seq(ChiselGeneratorAnnotation(() =>  // -X verilog 指定输出 Verilog，-td 指定输出目录 verilog/verilator；生成对象是无参的 Top。
    new Top())))
}
