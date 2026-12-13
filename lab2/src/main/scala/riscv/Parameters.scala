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
文件头说明（lab1 与 lab2 共用同一份，本文件两处内容完全相同）
角色：全 CPU 的“参数表/配置中心”。它不是硬件模块，不生成电路，只是一组编译期常量，
  供其它模块引用位宽、寄存器个数、内存大小、程序入口地址等，避免魔法数散落各处。
  改这里一处，引用它的所有端口位宽会跟着变——这正是集中定义参数的意义。
输入输出：无端口。object 是 Scala 单例对象，Parameters.AddrWidth 这样直接取用，
  不需要 new、不需要实例化；里面全是 val 常量，编译期就定死，不是运行时信号。
与邻居的连接：几乎每个模块都 import riscv.Parameters；例如 InstructionFetch 用
  EntryAddress 作 PC 复位值，RegisterFile 用 PhysicalRegisters 决定寄存器个数，
  CPUBundle 用 AddrWidth/DataWidth 定端口位宽，顶层 Top 用 MemorySizeInWords 定内存容量。
验收可能问：
  问：AddrBits 和 AddrWidth 有什么区别？答：前者是普通整数 32，后者是 Chisel 的
      位宽类型 32.W，写 UInt(Parameters.AddrWidth) 时要用后者。
  问：为什么入口地址是 0x1000 不是 0？答：本项目约定程序从 0x1000 开始装载执行，
      PC 复位值和 ROMLoader 的装载地址都用这个常量，两边必须一致。
  问：PhysicalRegisterAddrBits 为什么是 5？答：32 个寄存器，log2Up(32)=5，
      5 位地址正好编码 x0 到 x31。
  问：这里的 val 是硬件寄存器吗？答：不是，是 Scala 编译期常量，生成硬件时
      直接被替换成数字，不占电路资源。
*/

// 包声明：本文件属于 riscv 包。其它文件写 import riscv.Parameters 才能引用下面的常量；
// 同包文件（如 CPUBundle）可直接用 Parameters 而不必 import。
package riscv

// 导入 Chisel 核心库：UInt、Bool、.U、.W 等基本类型和字面量语法都来自这里。
// 末尾的下划线表示把包里所有成员引入当前作用域（Scala 的通配导入）。
import chisel3._
// 导入 Chisel 工具库：下面用到的 log2Up（向上取整的以 2 为底对数）就在 chisel3.util 里。
import chisel3.util._

// 定义单例对象 ImplementationType：给 CPU 的实现方式编号。本质是两个整数常量的集合，
// lab1、lab2 是单周期 CPU、根本不读它；它是为 lab3 流水线 CPU 预留的（lab3 的 CPU
// 构造参数用它选择三级/五级流水实现）。验收若被问到：答“本实验没用到，是后续实验的”。
object ImplementationType {
  // 三级流水实现的编号 = 0（lab3 用；lab1、lab2 未使用）。普通 Scala 整数，不是硬件信号。
  val ThreeStage = 0
  // 五级流水实现的编号 = 1（lab3 用；lab1、lab2 未使用）。
  val FiveStage = 1
// ImplementationType 对象定义结束。
}

// 定义单例对象 Parameters：下面所有 val 都是全工程共享的编译期常量。
// 注意命名规律：XxxBits 是普通整数（位数），XxxWidth 是对应的 Chisel 位宽 XxxBits.W，
// 前者给 Scala 计算用（如切片下标、log2Up），后者给 UInt(...) 定端口宽度用。
object Parameters {
  // 地址位数 = 32：本 CPU 是 RV32，PC 和访存地址都是 32 位，可寻址 4GB 空间。
  val AddrBits = 32
  // 地址位宽 = 32.W：.W 把整数转成 Chisel 的 Width 类型，写 UInt(Parameters.AddrWidth)
  // 即声明一个 32 位无符号信号。凡是地址端口（PC、访存地址）都用它。
  val AddrWidth = AddrBits.W

  // 指令位数 = 32：RV32I 指令定长 32 位，这也是顺序执行时 PC 要加 4（4 字节）的原因。
  val InstructionBits = 32
  // 指令位宽 = 32.W：指令端口（如 InstructionFetch 的 instruction 输出）用它声明宽度。
  val InstructionWidth = InstructionBits.W
  // 数据位数 = 32：通用寄存器、ALU 操作数、访存数据都是 32 位，与 RV32 的字长一致。
  val DataBits = 32
  // 数据位宽 = 32.W：寄存器堆读写数据、ALU 输入输出等数据端口用它声明宽度。
  val DataWidth = DataBits.W
  // 字节位数 = 8：一个字节 8 位，这是定义，不随字长变。
  val ByteBits = 8
  // 字节位宽 = 8.W：内存按字节组织时（如 BlockRAM 的每字节单元）用它声明宽度。
  val ByteWidth = ByteBits.W
  // 一个字包含的字节数 = 32 除以 8 = 4。注意 Scala 里两个 Int 相除是整数除法，
  // 32/8 恰好整除得 4，再 Math.ceil 向上取整、toInt 转回整数，结果仍是 4。
  // 潜在小坑：若将来 DataBits 不是 ByteBits 的整数倍，整数除法会先截断，ceil 就救不回来了；
  // 当前参数下无影响。WordSize 的用途：内存写掩码 write_strobe 有 4 位（一字 4 字节、
  // 每字节一位），sb/sh 指令靠它只写选中的字节。
  val WordSize = Math.ceil(DataBits / ByteBits).toInt

  // 通用寄存器个数 = 32：即 x0 到 x31。名字里的 Physical（物理）是框架沿用叫法，
  // 本 CPU 没有寄存器重命名，它就是指令集规定的 32 个体系结构寄存器。
  val PhysicalRegisters = 32
  // 寄存器地址位数 = log2Up(32) = 5：5 位正好区分 32 个寄存器。
  // log2Up 是 chisel3.util 的编译期函数，算“表示这么多个编号至少需要几位”。
  // 指令里 rs1、rs2、rd 字段也各是 5 位，与此对应。
  val PhysicalRegisterAddrBits = log2Up(PhysicalRegisters)
  // 寄存器地址位宽 = 5.W：RegisterFile 的读写地址端口、调试读地址端口用它声明宽度。
  val PhysicalRegisterAddrWidth = PhysicalRegisterAddrBits.W

  // CSR 地址位数 = 12：RISC-V 规定 CSR 地址空间 12 位（共 4096 个 CSR），
  // CSR 指令把地址放在指令的 [31:20] 字段，正好 12 位。lab1 没有 CSR 指令，
  // 这个参数 lab1 用不上，lab2 的 CSR 寄存器组和调试口才用。
  val CSRRegisterAddrBits = 12
  // CSR 地址位宽 = 12.W：lab2 CPUBundle 的 csr_regs_debug_read_address 用它声明宽度。
  // 注意和通用寄存器的 5 位地址区分：问“CSR 地址几位”答 12 位、通用寄存器答 5 位。
  val CSRRegisterAddrWidth = CSRRegisterAddrBits.W

  // 中断标志位数 = 32：外设中断请求用一个 32 位向量送进 CPU（lab2 的 interrupt_flag）。
  // 实际只用了最低两位：bit0 是 Timer、bit1 是 UART，其余位为 0；
  // 定义成 32 位是留足扩展空间，也与数据位宽对齐。lab1 无中断，不使用。
  val InterruptFlagBits = 32
  // 中断标志位宽 = 32.W：lab2 CPUBundle 与 CLINT 的 interrupt_flag 端口用它声明宽度。
  val InterruptFlagWidth = InterruptFlagBits.W

  // 暂停/停顿状态位数 = 3：流水线 CPU（lab3）用 3 位编码表示暂停哪几级。
  // lab1、lab2 是单周期、没有流水线暂停，本参数未被使用，是为 lab3 预留的。
  val HoldStateBits = 3
  // 停顿状态位宽 = 3.W：与上一行配套，lab1、lab2 未使用。注意名字一处叫 Hold、
  // 一处叫 Stall，指的是同一件事（流水线停顿），命名不统一但不影响功能。
  val StallStateWidth = HoldStateBits.W

  // 内存大小 = 32768 字节 = 32KB：板上/仿真中主存的容量。
  val MemorySizeInBytes = 32768
  // 内存大小换算成字数 = 32768 除以 4 = 8192 个 32 位字。内存模块按“字”寻址存储，
  // 顶层 Top 用这个数作 Memory 的 capacity 参数；字节地址转字地址要右移 2 位（除以 4）。
  val MemorySizeInWords = MemorySizeInBytes / 4

  // 程序入口地址 = 0x1000，写成 32 位 Chisel 字面量（.U(Parameters.AddrWidth) 指定位宽）。
  // 它有两处用途且必须一致：一是 InstructionFetch 里 PC 寄存器的复位值（开机从这里取指），
  // 二是 ROMLoader 把程序镜像装载到内存的起始地址。写成 Parameters.AddrWidth 是在
  // object 内部引用自己刚定义的成员，Scala 允许这样写。0x1000 是本项目约定，不是 RISC-V 规定。
  val EntryAddress = 0x1000.U(Parameters.AddrWidth)

  // 主设备个数 = 1：总线上发起访存的主设备只有 CPU 一个。lab1、lab2 未实际使用，
  // 是为 lab4 总线实验预留的参数。
  val MasterDeviceCount = 1
  // 从设备个数 = 8：地址空间最多挂 8 个从设备（如内存、Timer、UART、显示等 MMIO 外设）。
  val SlaveDeviceCount = 8
  // 从设备编号位数 = log2Up(8) = 3：用访存地址的最高 3 位（[31:29]）选设备，
  // 这就是 CPUBundle 里 deviceSelect 的位宽来源；例如 Timer 的地址 0x80000004
  // 最高 3 位是 100b=4，选中 4 号设备。log2Up 在编译期算出 3。
  val SlaveDeviceCountBits = log2Up(Parameters.SlaveDeviceCount)
// Parameters 对象定义结束，文件结束。
}
