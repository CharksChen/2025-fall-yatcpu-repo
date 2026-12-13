// Copyright 2022 Canbin Huang
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

/*
MemoryAccess.scala —— 访存模块（MEM 阶段），Lab2 版
角色：单周期 CPU 里管 load/store 的组合逻辑模块。它自己不存数据，
只做两件加工活：
1) load 时：外部存储器按字返回 32 位，本模块按 funct3 和地址低 2 位
挑出要的字节/半字/整字，并做符号扩展或零扩展，送 WB 写回 rd；
2) store 时：把 rs2 的低字节/低半字/整字移位对齐到目标字节道，
并生成 4 位 write_strobe 字节掩码，告诉存储器只写哪几道。
输入（大白话）：EX 算出的有效地址（rs1+偏移）；rs2 的值（store 要写的数据）；
ID 给的读/写使能；指令的 funct3（区分 lb/lh/lw/lbu/lhu 与 sb/sh/sw）；
外部存储器/MMIO 返回的 32 位读数据（经 memory_bundle.read_data）。
输出（大白话）：扩展好的 load 结果（送 WB）；经 memory_bundle 送往外部的
访存地址、写使能、写数据、字节掩码。
与邻居的连接：上游 EX（地址）、寄存器堆（rs2 值）、ID（使能）、指令本身（funct3）；
下游 WB（load 结果）和 CPU 对外访存口（经 CPU.scala 转接，地址高 3 位在
CPU.scala 里译码成 deviceSelect 并清零后送设备）。所以 MMIO 设备（如 Timer，
地址 0x80000004 写 limit、0x80000008 写 enabled）和普通 RAM 走的是同一套
RAMBundle 接口，本模块根本分不清对面是 RAM 还是 Timer——这正是 MMIO 的思想：
外设寄存器映射到内存地址空间，用普通 load/store 指令访问。
Lab2 相对 Lab1 的差异：本文件逻辑与 Lab1 完全相同，Lab2 没有改它。
变化在外围：CPU.scala 新增 deviceSelect 译码，板级顶层把高位地址路由给
Timer 等 MMIO 设备；Timer 产生中断后经 CLINT 处理，那条链不经过本模块。
验收若问“Lab2 访存改了什么”，答：MEM 本身没改，改的是地址译码和设备挂载，
MMIO 复用 Lab1 的访存通路。
普通 MEM 仍复用 Lab1 的数据通路。后续 Timer 作为 MMIO 设备，也使用 RAMBundle
的地址/数据/字节写掩码接口。
可能的验收问题：
问1：lb 和 lbu 只差什么？读到 0x80 时结果各是多少？
答：funct3 最高位：lb=000 符号扩展得 0xFFFFFF80（-128），lbu=100 零扩展得 0x00000080（128）。
问2：sb 写一个字节，为什么还要移位和 write_strobe 两样？
答：存储器按 32 位字组织，写数据总线是整字；移位把字节送到目标字节道的位置，strobe 只选通那一道，其余三道保持原值不被覆盖。
问3：为什么先给所有输出赋默认值，再在 when 分支里覆盖？
答：Chisel 组合输出必须在所有路径下都有驱动，否则报未初始化；先赋默认、后赋值覆盖先赋值（when 分支后写优先），是标准写法。
问4：访问 Timer 的 limit 寄存器（0x80000004）时，本模块看到的地址是什么？
答：完整地址 0x80000004；高 3 位译码和清零在 CPU.scala 做，Timer 实际收到内部偏移 0x4。本模块只管把地址和数据原样送出。
*/
package riscv.core // 包名：核心模块都在 riscv.core 包

import chisel3._ // Chisel 核心：Module、IO、Bundle、Flipped、when/elsewhen、Mux、Cat、Fill、VecInit 等
import chisel3.util._ // Chisel 工具库：本文件主要用 MuxLookup 查表和 log2Up（编译期算对数）
import peripheral.RAMBundle // 访存接口束定义（在 peripheral 包）：address/write_data/write_enable/write_strobe/read_data 五根信号
import riscv.Parameters // 全局参数：DataWidth=32、WordSize=4（每字 4 字节）、ByteBits=8 等

class MemoryAccess extends Module { // 访存模块定义；纯组合逻辑，无寄存器
  val io = IO(new Bundle() { // 端口集合；注意这里写 new Bundle() 带空括号，与其他文件 new Bundle 等价
    val alu_result = Input(UInt(Parameters.DataWidth)) // 输入：EX 算出的有效访存地址（32 位，rs1+立即数偏移），load/store 共用
    val reg2_data = Input(UInt(Parameters.DataWidth)) // 输入：rs2 寄存器值（32 位），store 时要写进内存的数据来源
    val memory_read_enable = Input(Bool()) // 输入：读使能，ID 在 load 类时给 1
    val memory_write_enable = Input(Bool()) // 输入：写使能，ID 在 store 类时给 1；与读使能互斥
    val funct3 = Input(UInt(3.W)) // 输入：指令[14:12] 共 3 位，区分读/写宽度和扩展方式

    val wb_memory_read_data = Output(UInt(Parameters.DataWidth)) // 输出：load 扩展好的 32 位结果，送 WB 作写回候选；非 load 时为 0

    val memory_bundle = Flipped(new RAMBundle) // 与外部存储器/MMIO 的接口束；RAMBundle 按设备视角定义（address 等是设备输入、read_data 是设备输出），本模块是发起方所以 Flipped 翻转全部方向：address/write_data/write_enable/write_strobe 变输出，read_data 变输入
  }) // 端口定义结束
  // 字节地址最低 2 位是 32 位字内偏移，用于选择 byte/half。
  val mem_address_index = io.alu_result(log2Up(Parameters.WordSize) - 1, 0).asUInt // 取地址[1:0] 作字内字节偏移（0~3）；log2Up(WordSize)=log2Up(4)=2，所以切[1:0]；asUInt 把切片明确成无符号数供查表/移位用；地址高位决定哪个字，低 2 位决定字内哪一道

  // 为组合输出提供默认值，store 分支再覆盖。
  // Chisel 规则：组合输出每条路径都必须有驱动；先赋默认值，后面的 when 分支再:= 覆盖，
  // 后赋值优先于先赋值，这是本文件反复用到的套路。
  io.memory_bundle.write_enable := false.B // 默认不写外部存储器；false.B 是 Chisel 布尔常量假；只有 store 分支才改成真
  io.memory_bundle.write_data := 0.U // 默认写数据为 0；store 分支再覆盖成 rs2 的值（移位对齐后）
  io.memory_bundle.address := io.alu_result // 访存地址直接送出：完整 32 位有效地址；高 3 位设备译码在 CPU.scala 做，本模块不处理
  io.memory_bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 默认字节掩码 4 位全 0（谁都不写）；VecInit 把 Scala 序列变成硬件向量，Seq.fill(4)(false.B) 生成 4 个假
  io.wb_memory_read_data := 0.U // 默认 load 结果为 0；load 分支再覆盖，非 load 指令 WB 也不会选这一路

  // load 路径：按 funct3 选择 LB/LH/LW/LBU/LHU 及扩展方式。
  when(io.memory_read_enable) { // when 是 Chisel 条件赋值（生成多路选择硬件，不是 Scala if）；读使能为真时走 load 加工
    val data = io.memory_bundle.read_data // 外部按字返回的 32 位原始数据起个短名 data；小端序：地址最低字节在 data[7:0]
    io.wb_memory_read_data := MuxLookup( // 按 funct3 查表选扩展方式，结果覆盖上面的默认值 0
      io.funct3, // 查找键：3 位 funct3
      0.U, // 默认值 0：funct3 是 011/110/111 等非法 load 编码时结果为 0
      IndexedSeq( // 五种 load 的加工表
        InstructionsTypeL.lb -> MuxLookup( // lb(000)：读字节符号扩展；再按字内偏移查表选哪一道字节
          mem_address_index, // 内层查找键：地址[1:0]，0~3 选字节道
          Cat(Fill(24, data(31)), data(31, 24)), // 默认即偏移 3：取最高字节 data[31:24]，符号位 data(31) 用 Fill 复制 24 份填高位，24+8=32；符号扩展让负数字节保持负数
          IndexedSeq( // 偏移 0/1/2 的三种取法（偏移 3 已作默认值）
            0.U -> Cat(Fill(24, data(7)), data(7, 0)), // 偏移 0：取最低字节 data[7:0]，符号位 data(7) 复制 24 份扩展
            1.U -> Cat(Fill(24, data(15)), data(15, 8)), // 偏移 1：取第二字节 data[15:8]，符号位 data(15) 扩展
            2.U -> Cat(Fill(24, data(23)), data(23, 16)) // 偏移 2：取第三字节 data[23:16]，符号位 data(23) 扩展
          ) // 内层字节选择表结束
        ), // lb 条目结束
        InstructionsTypeL.lbu -> MuxLookup( // lbu(100)：读字节零扩展；选字节道方式同 lb，只是高位填 0
          mem_address_index, // 内层查找键：地址[1:0]
          Cat(Fill(24, 0.U), data(31, 24)), // 默认即偏移 3：取最高字节，高 24 位填 0（Fill(24, 0.U) 就是 24 个 0）
          IndexedSeq( // 偏移 0/1/2 的三种取法
            0.U -> Cat(Fill(24, 0.U), data(7, 0)), // 偏移 0：最低字节零扩展
            1.U -> Cat(Fill(24, 0.U), data(15, 8)), // 偏移 1：第二字节零扩展
            2.U -> Cat(Fill(24, 0.U), data(23, 16)) // 偏移 2：第三字节零扩展
          ) // 内层字节选择表结束
        ), // lbu 条目结束
        InstructionsTypeL.lh -> Mux( // lh(001)：读半字符号扩展；Mux 二选一选低半字还是高半字
          mem_address_index === 0.U, // 条件：字内偏移为 0（=== 硬件相等比较）；半字访问本应 2 字节对齐，偏移只该是 0 或 2
          Cat(Fill(16, data(15)), data(15, 0)), // 真值：取低半字 data[15:0]，符号位 data(15) 复制 16 份扩展，16+16=32
          Cat(Fill(16, data(31)), data(31, 16)) // 假值：取高半字 data[31:16]，符号位 data(31) 扩展；注意偏移 1/3 这种非对齐访问也会落到这里被当高半字处理，本实现不报非对齐异常
        ), // lh 条目结束
        InstructionsTypeL.lhu -> Mux( // lhu(101)：读半字零扩展；选半字方式同 lh，高位填 0
          mem_address_index === 0.U, // 条件：偏移为 0 选低半字
          Cat(Fill(16, 0.U), data(15, 0)), // 真值：低半字零扩展
          Cat(Fill(16, 0.U), data(31, 16)) // 假值：高半字零扩展；非对齐偏移同样被当高半字，不报错
        ), // lhu 条目结束
        InstructionsTypeL.lw -> data // lw(010)：整字直通，32 位原样送 WB，不挑字节不扩展
      ) // 五种 load 加工表结束
    ) // 外层 MuxLookup 结束，load 结果同拍出
  // store 路径：根据 SB/SH/SW 决定 write_data 和每字节 strobe。
  }.elsewhen(io.memory_write_enable) { // elsewhen 是 when 的否则如果分支；读使能为假且写使能为真时走 store（两者互斥，优先级其实无所谓）
    io.memory_bundle.write_data := io.reg2_data // 先把 rs2 整字放上写数据总线，覆盖默认值 0；sb/sh 分支下面再覆盖成移位对齐版本（后赋值优先）
    io.memory_bundle.write_enable := true.B // 拉高写使能通知外部存储器/MMIO 本拍要写；true.B 是布尔常量真
    io.memory_bundle.write_strobe := VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 字节掩码先清零，下面按 sb/sh/sw 只打开目标道；与默认值重复赋一次，保证 store 路径内掩码确定
    when(io.funct3 === InstructionsTypeS.sb) { // sb(000)：只写 1 字节
      io.memory_bundle.write_strobe(mem_address_index) := true.B // 只选通偏移指向的那一条字节道；向量动态下标赋值，硬件上是译码器生成一位热掩码
      io.memory_bundle.write_data := io.reg2_data(Parameters.ByteBits, 0) << (mem_address_index << log2Up(Parameters.ByteBits).U) // 把 rs2 低字节移到目标道：左移量=偏移*8（偏移左移 log2Up(8)=3 位即乘 8）；注意切片是[8:0] 共 9 位而非[7:0]，多出的 bit8 会落到相邻道，但 strobe 只选通目标道，多余位被掩码挡住不落盘
    }.elsewhen(io.funct3 === InstructionsTypeS.sh) { // sh(001)：写 2 字节（半字）
      when(mem_address_index === 0.U) { // 偏移 0：写低半字（字节道 0、1）
        for (i <- 0 until Parameters.WordSize / 2) { // Scala 编译期循环展开：i=0,1，生成两条硬件赋值，不是运行时循环
          io.memory_bundle.write_strobe(i) := true.B // 选通字节道 i（低两道），掩码为 0011
        } // for 循环结束
        io.memory_bundle.write_data := io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0) // 写数据取 rs2 低半字放低位不移位；切片实际是[16:0] 共 17 位而非[15:0]，多出的 bit16 落在道 2 位置，被掩码 0011 挡住
      }.otherwise { // otherwise 是 when 的否则分支：偏移非 0（正常应为 2）写高半字
        for (i <- Parameters.WordSize / 2 until Parameters.WordSize) { // 编译期展开 i=2,3
          io.memory_bundle.write_strobe(i) := true.B // 选通高两道，掩码为 1100
        } // for 循环结束
        io.memory_bundle.write_data := io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0) << (Parameters // 把低半字左移 16 位送到高半字位置；表达式跨行，移位量在下一行（同样多带 1 位，被掩码挡住）
          .WordSize / 2 * Parameters.ByteBits) // 移位量续行：WordSize/2*ByteBits=2*8=16 位；行首的点是 Scala 跨行链式写法的续接
      } // sh 偏移二选一结束；非对齐偏移 1/3 也被当高半字处理，不报错
    }.elsewhen(io.funct3 === InstructionsTypeS.sw) { // sw(010)：写完整字
      for (i <- 0 until Parameters.WordSize) { // 编译期展开 i=0,1,2,3
        io.memory_bundle.write_strobe(i) := true.B // 四条字节道全选通，掩码 1111；write_data 已是 rs2 整字，无需再改
      } // for 循环结束
    } // sb/sh/sw 三选一结束；funct3 为其他值时掩码保持全 0，等于不写，安全
  } // load/store 二选一结束；两者都为假时保持默认值：不写、结果 0
} // MemoryAccess 模块结束；纯组合逻辑，真正的存储发生在外部 RAM/MMIO 的时钟沿
