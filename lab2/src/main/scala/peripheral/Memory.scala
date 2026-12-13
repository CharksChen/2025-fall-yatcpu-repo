// Copyright 2021 Howard Lau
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
数据存储器与统一访存接口定义，含三个类：
1) RAMBundle：所有“可寻址从设备”（RAM、Timer、UART、显示器……）共用的访存端口定义，
以从设备视角写方向：address/write_data/write_enable/write_strobe 是输入，read_data 是输出；
CPU 和 ROMLoader 作为主设备使用时用 Flipped(...) 把方向整体翻转。
2) BlockRAM：读写地址分离的块 RAM 模板，供 CharacterDisplay 的字符缓冲用；
写法刻意贴合综合工具的 Block RAM 推断模板（SyncReadMem + 字节写掩码）。
3) Memory：主存 RAM。指令和数据同放一处（冯·诺依曼），所以它有三个读口：
bundle.read_data（CPU 数据访存）、instruction（CPU 取指）、debug_read_data（调试观察），
外加一个带字节使能的写口。capacity 是字数（elaboration 参数），如 8192 字 = 32KB。
地址与译码：本模块内部不做 MMIO 译码。CPU 用访存地址最高 3 位 addr[31:29] 作 deviceSelect
（SlaveDeviceCount=8），板级 Top 据此选设备：0=本 Memory（0x00000000 段）、1=字符显示
（0x20000000 段）、2=UART（0x40000000 段）、4=Timer（0x80000000 段，Lab2）；送进设备的
地址高 3 位已被 CPU 清零，只剩窗口内偏移。所以 Memory 看到的永远是“自己窗口内”的字节地址，
它只做一件事：右移 2 位把字节地址换成字索引。字节级选择（sb/sh 只写某几个字节、lb/lh
取哪几字节并做符号扩展）由 CPU 内的 MemoryAccess 配合 write_strobe 完成，本模块只按
strobe 掩码逐字节写入，不关心指令类型。
时序：SyncReadMem 是同步读——本拍给地址，下一拍 read_data 才是该地址的数据；
写也是在时钟边沿生效。CPU 四分频正是为了让同步读数据在一个 CPU 周期内稳定下来。
可能的验收问题：
Q1：为什么地址要右移 2 位？ A：RAM 按 32 位字组织，字节地址低 2 位是字内字节偏移，
除以 4（右移 2）才是字索引；低 2 位由 MemoryAccess 拿去选字节通道。
Q2：write_strobe 是什么？ A：4 位字节写掩码，每位对应一个字节通道（小端：strobe(0)
对应最低字节 bits[7:0]）；sb 只置其中一位，sw 四位全置，实现“只改一个字节”。
Q3：为什么用 SyncReadMem 不用 Mem？ A：同步读能被综合成 FPGA 的 Block RAM，
容量大、省逻辑资源；代价是读延迟一拍，靠 CPU 分频和取指时序安排消化。
Q4：MMIO 地址怎么区分 RAM 和 Timer？ A：不在本模块区分；CPU 译出 deviceSelect，
Top 把总线接到对应设备，Timer 收到的是清掉高 3 位后的偏移（如 0x4 写 limit）。
*/
package peripheral // 包名：外设模块都在 peripheral 包下

import chisel3._ // Chisel 本体：Bundle/Module/SyncReadMem/when/Vec 等
import chisel3.util._ // Chisel 工具库（本文件未显式用到其中符号，属通用导入）
import riscv.Parameters // 全局参数：AddrWidth=32.W、DataWidth=32.W、WordSize=4、ByteWidth=8.W 等

// RAMBundle 以设备为视角定义输入/输出，CPU 侧会 Flipped 反转方向（原注释，保留）。
// RAMBundle 统一描述普通 RAM 和 Timer 等 MMIO 的访问端口；write_strobe 为按字节写掩码，
// 32 位字对应 4 位（原文件头注释要点，并入此处）。
class RAMBundle extends Bundle { // 访存接口打包定义；本身不是模块，只是端口形状
val address = Input(UInt(Parameters.AddrWidth)) // 输入：字节地址，32 位（高 3 位已被 CPU 清零，是设备窗口内偏移）
val write_data = Input(UInt(Parameters.DataWidth)) // 输入：要写入的 32 位数据（sb/sh 时 MemoryAccess 已把字节移到正确通道）
val write_enable = Input(Bool()) // 输入：写使能，1 位；为 1 的那拍在时钟边沿执行写
val write_strobe = Input(Vec(Parameters.WordSize, Bool())) // 输入：字节写掩码，Vec(4, Bool)，strobe(i)=1 才写第 i 个字节（小端，i=0 最低字节）
val read_data = Output(UInt(Parameters.DataWidth)) // 输出：读出的 32 位整字（RAM 是同步读，晚一拍；Timer 等寄存器设备是组合读）
} // RAMBundle 结束：主设备侧用 Flipped(new RAMBundle) 后，上面每个方向全部翻转
// The purpose of this module is to help the synthesis tool recognize
// our memory as a Block RAM template
// （原英文注释：本模块的写法是为了让综合工具把它识别为 Block RAM 模板。）
class BlockRAM(capacity: Int) extends Module { // 块 RAM：capacity 是字数（elaboration 期 Scala 整数，不是硬件信号）
val io = IO(new Bundle { // 端口定义：读写地址分离，适合显示缓冲这类“一边写一边扫读”的场景
val read_address = Input(UInt(Parameters.AddrWidth)) // 输入：读字节地址，32 位
val write_address = Input(UInt(Parameters.AddrWidth)) // 输入：写字节地址，32 位（与读地址独立，可同拍读写不同位置）
val write_data = Input(UInt(Parameters.DataWidth)) // 输入：写数据，32 位整字
val write_enable = Input(Bool()) // 输入：写使能，1 位
val write_strobe = Input(Vec(Parameters.WordSize, Bool())) // 输入：4 位字节写掩码，逐字节决定写不写

val debug_read_address = Input(UInt(Parameters.AddrWidth)) // 输入：调试读字节地址，32 位（独立读口，不干扰正常读写）

val read_data = Output(UInt(Parameters.DataWidth)) // 输出：正常读口数据，32 位，同步读晚一拍
val debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：调试读口数据，32 位，同步读晚一拍
}) // IO 定义结束
val mem = SyncReadMem(capacity, Vec(Parameters.WordSize, UInt(Parameters.ByteWidth))) // ★存储阵列：capacity 个字，每字拆成 Vec(4, UInt(8.W)) 四个字节通道，才能按字节掩码写；SyncReadMem=同步读存储器
when(io.write_enable) { // when 是硬件条件：写使能为 1 时才生成下面的写逻辑（综合成写使能门控）
val write_data_vec = Wire(Vec(Parameters.WordSize, UInt(Parameters.ByteWidth))) // 组合线：把 32 位写数据拆成 4 个字节的中间向量
for (i <- 0 until Parameters.WordSize) { // elaboration 期 Scala 循环，展开生成 4 条并行连线（i=0,1,2,3），不是硬件循环
write_data_vec(i):= io.write_data((i + 1) * Parameters.ByteBits - 1, i * Parameters.ByteBits) // 取第 i 字节：i=0 取 bits[7:0]、i=1 取 bits[15:8]……小端序，低字节在低位
} // 4 个字节通道连线展开完毕
mem.write((io.write_address >> 2.U).asUInt, write_data_vec, io.write_strobe) // ★同步写：字索引=字节地址右移 2；第三参是字节掩码，只有 strobe(i)=1 的字节被更新，其余保持原值
} // when 结束：write_enable=0 时不写，存储内容保持
io.read_data:= mem.read((io.read_address >> 2.U).asUInt, true.B).asUInt // 同步读口：字索引=读地址右移 2，true.B 表示读使能常开；.asUInt 把 Vec(4 字节) 拼回 32 位（低字节在低位）；数据下一拍有效
io.debug_read_data:= mem.read((io.debug_read_address >> 2.U).asUInt, true.B).asUInt // 调试同步读口：与正常读口并行，互不干扰；同样下一拍出数据
} // BlockRAM 结束

// 普通内存提供取指/数据访问路径；按 32 位字索引时需要将字节地址右移 2（原注释，保留）。
class Memory(capacity: Int) extends Module { // 主存 RAM：capacity 字数，如测试里 8192 字=32KB、板级 Parameters.MemorySizeInWords=8192
val io = IO(new Bundle { // 端口定义
val bundle = new RAMBundle // 数据访存口：整包 RAMBundle（从设备视角），接 CPU 或 ROMLoader 的 Flipped 总线

val instruction = Output(UInt(Parameters.DataWidth)) // 输出：取指读出的 32 位指令
val instruction_address = Input(UInt(Parameters.AddrWidth)) // 输入：取指字节地址（PC），32 位

val debug_read_address = Input(UInt(Parameters.AddrWidth)) // 输入：调试读字节地址，32 位（测试台/板级开关观察内存用）
val debug_read_data = Output(UInt(Parameters.DataWidth)) // 输出：调试读数据，32 位，同步读晚一拍
}) // IO 定义结束

val mem = SyncReadMem(capacity, Vec(Parameters.WordSize, UInt(Parameters.ByteWidth))) // ★存储阵列：capacity 个 32 位字，每字 4 个字节通道；指令、数据、调试三个读口共用同一阵列
when(io.bundle.write_enable) { // 写使能为 1 时才写（store 指令或 ROMLoader 搬运程序时）
val write_data_vec = Wire(Vec(Parameters.WordSize, UInt(Parameters.ByteWidth))) // 组合线：32 位写数据拆字节的中间向量
for (i <- 0 until Parameters.WordSize) { // elaboration 期展开 4 条字节连线
write_data_vec(i):= io.bundle.write_data((i + 1) * Parameters.ByteBits - 1, i * Parameters.ByteBits) // 第 i 字节取 bits[8i+7:8i]，小端序
} // 字节拆分连线展开完毕
mem.write((io.bundle.address >> 2.U).asUInt, write_data_vec, io.bundle.write_strobe) // ★同步写：字索引=地址右移 2（低 2 位字节偏移在此丢弃，已由 MemoryAccess 转成 strobe 和数据移位）；按 strobe 逐字节更新
} // when 结束：不写时内容保持
io.bundle.read_data:= mem.read((io.bundle.address >> 2.U).asUInt, true.B).asUInt // 数据读口：与写口共用 bundle.address（同一拍要么读要么写，由 CPU 控制信号决定）；同步读，下一拍出整字，lb/lh 的字节选择与符号扩展在 MemoryAccess 做
io.debug_read_data:= mem.read((io.debug_read_address >> 2.U).asUInt, true.B).asUInt // 调试读口：独立地址，测试台查内存结果、板级用开关+LED 观察都走这里；同步读晚一拍
io.instruction:= mem.read((io.instruction_address >> 2.U).asUInt, true.B).asUInt // ★取指读口：PC 右移 2 作字索引读出指令；程序由 ROMLoader 预先搬到 0x1000 起，所以取指和数据访问落在同一 RAM
} // Memory 结束
