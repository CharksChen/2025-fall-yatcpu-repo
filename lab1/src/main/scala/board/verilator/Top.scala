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
 * 文件头说明 · lab1 Verilator 仿真顶层 Top.scala
 * 作用：这是给 Verilator 仿真用的极薄顶层，里面只实例化一个 CPU，不实例化 Memory/UART；
 *  内存、指令供给、UART 输出拦截都由外部 C++ 仿真程序（verilog/verilator/sim_main.cpp）完成。
 * 顶层引脚：io 直接就是 CPU 的 CPUBundle（见 riscv/CPUBundle.scala），另有 Chisel Module 隐含的 clock 与 reset；
 *  生成 Verilog 后端口形如 clock、reset、io_instruction、io_instruction_address、io_memory_bundle_*、io_deviceSelect 等，
 *  由 C++ 程序逐拍驱动/采样。instruction_address 是 CPU 输出的 PC，instruction 与 instruction_valid 由外部喂入；
 *  memory_bundle 是 CPU 的数据访存口（地址/写数据/写使能/字节选通输出，读数据输入）。
 * 时钟与复位：本文件不分频、不产生时钟；clock/reset 全由仿真程序拨动（sim_main.cpp 先拉高 reset 再释放，逐拍翻转 clock）。
 * 地址映射：CPU 用访存地址最高 3 位作 deviceSelect 并在此引出到顶层，外部程序据此拦截：deviceSelect=2
 *  （0x4000_0000 段）且写使能时把写数据当 UART 字符打印到控制台；其余访问落到 C++ 维护的内存数组。
 *  注意送到顶层的 memory_bundle.address 已被 CPU 清掉最高 3 位，所以外部看到的是段内偏移，靠 deviceSelect 区分设备。
 * 与 lab2 版差异：lab1 的 CPUBundle 只有一组通用寄存器调试口 debug_read_address/data，没有 CSR 调试口、
 *  也没有 interrupt_flag 输入（lab1 还没有 CSR/CLINT 中断机制）。
 * 注意：本文件 import 了 peripheral._ 与 Parameters，但文件内并未直接使用（外设不在此实例化、参数都封装在
 *  CPUBundle 内部），属冗余导入，删掉不影响功能；本次只加注释，未动代码。
 * 可能的验收问题：
 *  Q1：为什么这里没有 Memory 和 UART？A：仿真时它们由 C++ 程序模拟，Top 只暴露 CPU 接口，方便 Verilator 逐拍控制。
 *  Q2：deviceSelect 为什么要引出？A：外部程序靠它判断这次访存是普通内存还是 UART（=2 时拦截打印字符）。
 *  Q3：debug_read_address/data 干什么？A：仿真/测试时按地址读通用寄存器堆的值，观察程序运行结果，不参与正常执行。
 *  Q4：instruction_valid 谁给？A：外部仿真程序给，=1 时 CPU 才把喂入的 instruction 当有效指令推进 PC。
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
  val io = IO(new CPUBundle)  // io 直接复用 CPU 的接口束：取指口、访存口、deviceSelect、寄存器调试口一并引出。

  // 实例化 CPU 本体（单周期五级数据通路在 riscv/core/CPU.scala 内组装）。
  val cpu = Module(new CPU)  // 唯一的实例：CPU。
  cpu.io.debug_read_address := io.debug_read_address  // 调试读地址：外部给寄存器编号（5 位，x0..x31），转发给 CPU 寄存器堆。
  io.debug_read_data := cpu.io.debug_read_data  // 调试读数据：把 CPU 读出的寄存器值送回顶层，供仿真程序检查结果。

  // 下面把 CPU 的设备选择信号引出：注释原文 intercept UART signals，指外部程序据此拦截 UART 写并打印。
  // intercept UART signals
  io.deviceSelect := cpu.io.deviceSelect  // 引出设备选择（访存地址最高 3 位）：=2 表示访问 UART 段，外部程序拦截打印；其余按内存处理。

  // CPU instruction input is controlled by external codes  // 注释原文：CPU 的指令输入由外部代码控制——即下面三行，指令不来自片上 ROM，而由 C++ 程序按 PC 喂入。
  io.memory_bundle <> cpu.io.memory_bundle  // 双向整束连接访存口：地址/写数据/写使能/字节选通向外，读数据向内，一行接完 RAMBundle 的全部信号。
  io.instruction_address := cpu.io.instruction_address  // 把 CPU 的 PC（取指地址）引出，外部程序据此从内存数组取指令。
  cpu.io.instruction := io.instruction  // 外部取到的指令字喂回 CPU。
  cpu.io.instruction_valid := io.instruction_valid  // 指令有效标志由外部给：为 1 时 CPU 才推进执行，仿真程序通常恒给 1。
}

// ---- Verilog 生成入口：运行此对象即把上面的 Top 生成为 Verilog，供 Verilator 编译 ----
object VerilogGenerator extends App {  // Scala 应用入口对象，运行它生成 Verilog。
  (new ChiselStage).execute(Array("-X", "verilog", "-td", "verilog/verilator"), Seq(ChiselGeneratorAnnotation(() =>  // -X verilog 指定输出 Verilog，-td 指定输出目录 verilog/verilator；生成对象是无参的 Top。
    new Top())))
}
