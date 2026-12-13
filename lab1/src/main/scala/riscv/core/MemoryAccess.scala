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
================================================================================
文件头 · MemoryAccess.scala（访存阶段 MEM，单周期 CPU 的第四阶段）
================================================================================

处理 load（读内存）和 store（写内存）指令与数据内存之间的“字节级”细节。
外界内存一次总是读写一整个 32 位字（4 个字节），但 RISC-V 有按字节、
半字（2 字节）、字三种粒度的访存指令，所以本模块要做两件转换：
读的时候，从读回的 32 位字里挑出目标字节/半字，再按指令要求做符号
扩展或零扩展到 32 位；写的时候，把要写的数据移位到目标字节位置，
并产生 4 位字节写掩码（write_strobe）告诉内存只改哪几个字节、其余
保持不变。本模块是纯组合逻辑，没有寄存器；真正的存储阵列在 CPU 外部
（peripheral/Memory.scala 的 SyncReadMem），本模块只负责“整理数据和
控制信号”。另外注意：本模块不做 MMIO 地址判断——它把 ALU 算出的地址
原样发出去，选内存还是选外设由 CPU.scala 用地址最高 3 位译码
（deviceSelect）决定，本文件里没有任何地址比较逻辑。


alu_result 执行阶段算出的访存地址（基址 rs1 + 偏移立即数），32 位。
reg2_data rs2 寄存器的值，store 指令要写入内存的数据，32 位。
memory_read_enable 译码给的读使能：是 load 指令时为真。
memory_write_enable 译码给的写使能：是 store 指令时为真（与读使能不会同真）。
funct3 指令的 funct3 字段（3 位）：区分 lb/lh/lw/lbu/lhu
或 sb/sh/sw，即读写粒度与扩展方式。
memory_bundle.read_data 外界内存按地址读回的整个 32 位字（经接口束进来）。


wb_memory_read_data 整理好的 load 结果（已选字节、已扩展），送写回阶段。
memory_bundle.address 发给外界的访存地址（等于 alu_result 原样）。
memory_bundle.write_enable 写使能：store 时为真，通知外界真正写入。
memory_bundle.write_data 整理好的写数据（sb/sh 已移位到目标位置）。
memory_bundle.write_strobe 4 位字节写掩码：哪位为真就写哪个字节。


上游：alu_result 来自执行模块，reg2_data 来自寄存器堆读端口 2，
两个使能来自译码模块，funct3 直接从指令 [14:12] 切出。
下游：wb_memory_read_data 送写回模块（load 指令写回寄存器的就是它）；
memory_bundle 经 CPU 顶层转接外界，地址高 3 位在顶层被译成
deviceSelect 并清零后才发出，所以外界设备看到的是窗口内偏移。


小端序：地址低的字节放在字的低位。地址偏移 0 对应 data[7:0]，偏移 1
对应 data[15:8]，偏移 2 对应 data[23:16]，偏移 3 对应 data[31:24]。
符号扩展：lb/lh 把读到的字节/半字的最高位（符号位）复制填满高位，
保持有符号数值不变；零扩展：lbu/lhu 高位全填 0，按无符号数理解。
默认值加覆盖：先给所有输出赋安全默认值（不写、数据为 0），再在
when 分支里覆盖——Chisel 里同一信号后写的赋值优先级更高。


Q1：为什么读一个字节要先把整个字读回来再挑？
A1：内存硬件按字组织、一次读出 32 位，字节选择只能在 CPU 侧用多路
选择器完成；地址低 2 位不参与选字、只用来在字内挑字节。
Q2：sb 只写一个字节，为什么还要移位数据并给掩码，两样缺一不可吗？
A2：缺一不可：掩码告诉内存“只改第 k 个字节”，移位保证要写的字节值
正好落在第 k 个字节的位置上；只给掩码不移位会把错误位置的字节
写进去，只移位不给掩码会把相邻字节冲掉。
Q3：lb 和 lbu 读同一个字节 0x80，结果差多少？
A3：lb 符号扩展得 0xFFFFFF80（有符号数 -128），lbu 零扩展得
0x00000080（无符号数 128），区别只在高位填符号位还是填 0。
Q4：非访存指令（如 add）经过本模块时会不会误写内存？
A4：不会：读写使能都为假，只执行开头的默认值赋值，write_enable 为
false、掩码全 false，外界内存不会有任何写入，读出数据也被置 0
且写回阶段不会选它。
================================================================================
*/

package riscv.core // 包名：与译码、执行等核心模块同属 riscv.core 包，可直接引用其中定义的 funct3 编码常量

import chisel3._ // 导入 Chisel 核心：Module、IO、Bundle、Input/Output、UInt、Bool、Mux、when/elsewhen、:= 等
import chisel3.util._ // 导入 util 工具集：本文件用到 MuxLookup（查表选择）、Cat（拼接）、Fill（重复位）、VecInit（构造向量常量）、log2Up（向上取整的以 2 为底对数）
import peripheral.RAMBundle // 导入内存接口束定义：RAMBundle 在 peripheral/Memory.scala 中定义，包含 address/write_data/write_enable/write_strobe/read_data 五个信号
import riscv.Parameters // 导入全局参数：DataWidth=32.W、WordSize=4（一个字 4 字节）、ByteBits=8 等

class MemoryAccess extends Module { // 定义访存模块；extends Module 表示可综合的硬件模块，本模块为纯组合逻辑、无内部寄存器
val io = IO(new Bundle() { // io 是本模块全部对外端口；Bundle 把一束信号打包，IO(...) 把它声明为模块接口
val alu_result = Input(UInt(Parameters.DataWidth)) // 输入：ALU 算出的访存地址（rs1 + 偏移），32 位；load/store 时有效，其余指令时是运算结果、本模块不用
val reg2_data = Input(UInt(Parameters.DataWidth)) // 输入：rs2 寄存器的值，32 位；store 指令要写入内存的数据来源（sb 取低 8 位、sh 取低 16 位、sw 取全部 32 位）
val memory_read_enable = Input(Bool()) // 输入：读使能（1 位布尔），译码判断为 L 型 load 指令时为真，控制本模块是否整理读回数据
val memory_write_enable = Input(Bool()) // 输入：写使能（1 位布尔），译码判断为 S 型 store 指令时为真，控制本模块是否产生写信号；与读使能互斥
val funct3 = Input(UInt(3.W)) // 输入：指令 funct3 字段，3 位；load 时区分 lb/lh/lw/lbu/lhu，store 时区分 sb/sh/sw，编码常量定义在 InstructionDecode.scala

val wb_memory_read_data = Output(UInt(Parameters.DataWidth)) // 输出：整理好的 load 结果，32 位，供写回模块 WriteBack 选用；非 load 指令时为 0 且不会被写回选中

val memory_bundle = Flipped(new RAMBundle) // 与外界内存/外设的接口束；Flipped 把 Bundle 内每个信号方向翻转：RAMBundle 原本站在内存角度定义（address/write_* 是 Input、read_data 是 Output），翻转后站在本模块角度 address/write_* 变 Output、read_data 变 Input，正好符合“CPU 发地址和写数据、内存回读数据”
}) // Bundle 定义结束，端口声明完毕
// 字内偏移：访存地址的最低 2 位。log2Up(Parameters.WordSize) 即
// log2Up(4)=2，所以切片是 alu_result(1, 0)，取值 0 到 3。
// 原理：内存按 4 字节一个字组织，地址高位选“第几个字”，低 2 位选
// “字内第几个字节”（等价于地址对 4 取余）。本模块只关心字内偏移，
// 选字由外界内存拿完整地址右移 2 位完成。asUInt 是把切片结果明确
// 转成无符号数（切片本就是 UInt，这里主要是写明类型、方便后面当
// MuxLookup 的键和向量下标使用）。
val mem_address_index = io.alu_result(log2Up(Parameters.WordSize) - 1, 0).asUInt // 取字内偏移（地址低 2 位，0 到 3）：决定读/写字内哪个字节或半字，等价于地址除以 4 的余数

// 下面五行是“默认值”：先把所有输出置于安全状态，后面 when 分支里
// 再按需覆盖。Chisel 语义：同一信号多次:= 赋值，后写的优先级更高，
// 且 when 条件不成立时保持先前的值。这样写的好处是每根输出线在任何
// 情况下都有驱动，不会产生锁存器或悬空，也保证非访存指令不误动作。
io.memory_bundle.write_enable:= false.B // 默认不写内存：写使能为假；false.B 是硬件布尔常量假
io.memory_bundle.write_data:= 0.U // 默认写数据为 0：32 位输出赋无符号常量 0（位宽自动扩展到端口宽度）
io.memory_bundle.address:= io.alu_result // 默认（其实也是始终）把 ALU 算出的访存地址原样发给外界：本模块不做地址译码或 MMIO 判断，选设备由 CPU 顶层用地址高 3 位完成
io.memory_bundle.write_strobe:= VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 默认字节写掩码全假：VecInit 构造一个 4 元布尔向量，Seq.fill(4)(false.B) 生成四个 false，即四个字节都不写
io.wb_memory_read_data:= 0.U // 默认 load 结果为 0：非 load 指令时写回阶段不会选它，置 0 只是保证信号有确定值

when(io.memory_read_enable) { // 若是 load 指令（读使能为真）：整理外界读回的字；when 是 Chisel 的条件赋值结构，条件为真时内部赋值覆盖前面的默认值
val data = io.memory_bundle.read_data // 给读回的 32 位字起个短名 data，方便下面反复切片；这只是 Scala 层面的别名，不产生新硬件
io.wb_memory_read_data:= MuxLookup( // 按 funct3 查表决定 load 结果如何整理；MuxLookup(键, 默认值, 键值对表)，覆盖开头的默认值 0
io.funct3, // 查表的键：funct3（3 位），区分五种 load 指令
0.U, // 默认值：funct3 不是任何已知 load 编码时结果为 0（安全兜底）
IndexedSeq( // 键值对表开始：每项是 funct3 编码 -> 整理好的 32 位结果
InstructionsTypeL.lb -> MuxLookup( // lb（funct3=000）：读一个字节并符号扩展；内层再按字内偏移查表挑字节
mem_address_index, // 内层查表的键：字内偏移（0 到 3）
Cat(Fill(24, data(31)), data(31, 24)), // 内层默认值对应偏移 3：取最高字节 data[31:24]，高位用它的符号位 data(31) 重复填 24 位；Cat 把 Fill 的结果放高位、字节放低位，拼成 24+8=32 位，这就是符号扩展
IndexedSeq( // 内层键值对表：偏移 0/1/2 各对应一个字节位置（小端序，偏移越大字节位置越高）
0.U -> Cat(Fill(24, data(7)), data(7, 0)), // 偏移 0：取最低字节 data[7:0]，用其符号位 data(7) 填满高 24 位
1.U -> Cat(Fill(24, data(15)), data(15, 8)), // 偏移 1：取第二字节 data[15:8]，用其符号位 data(15) 填满高 24 位
2.U -> Cat(Fill(24, data(23)), data(23, 16)) // 偏移 2：取第三字节 data[23:16]，用其符号位 data(23) 填满高 24 位；偏移 3 已由上面的默认值覆盖，所以表里不用再写
) // 内层键值对表结束
), // lb 分支结束
InstructionsTypeL.lbu -> MuxLookup( // lbu（funct3=100）：读一个字节并零扩展；结构与 lb 完全相同，区别只在高位填 0 而不是符号位
mem_address_index, // 内层查表的键：字内偏移（0 到 3）
Cat(Fill(24, 0.U), data(31, 24)), // 内层默认值对应偏移 3：取最高字节 data[31:24]，高 24 位全填 0（Fill(24, 0.U) 即 24 个 0 位），这就是零扩展
IndexedSeq( // 内层键值对表：偏移 0/1/2 各对应一个字节位置
0.U -> Cat(Fill(24, 0.U), data(7, 0)), // 偏移 0：取最低字节 data[7:0]，高位填 0
1.U -> Cat(Fill(24, 0.U), data(15, 8)), // 偏移 1：取第二字节 data[15:8]，高位填 0
2.U -> Cat(Fill(24, 0.U), data(23, 16)) // 偏移 2：取第三字节 data[23:16]，高位填 0；偏移 3 由默认值覆盖
) // 内层键值对表结束
), // lbu 分支结束
InstructionsTypeL.lh -> Mux( // lh（funct3=001）：读一个半字（16 位）并符号扩展；半字只有低半/高半两种位置，用二选一 Mux 即可，不必查表
mem_address_index === 0.U, // 条件：字内偏移是否为 0；合法 lh 的偏移只能是 0 或 2（半字对齐），偏移 1/3 是非对齐访问，本设计不报异常、会落入 else 分支按高半字处理
Cat(Fill(16, data(15)), data(15, 0)), // 条件为真（偏移 0）：取低半字 data[15:0]，用其符号位 data(15) 填满高 16 位，拼成 16+16=32 位
Cat(Fill(16, data(31)), data(31, 16)) // 条件为假（偏移 2）：取高半字 data[31:16]，用其符号位 data(31) 填满高 16 位

), // lh 分支结束（上一行空行是原代码自带的，不影响逻辑）
InstructionsTypeL.lhu -> Mux( // lhu（funct3=101）：读一个半字并零扩展；与 lh 结构相同，区别只在高位填 0
mem_address_index === 0.U, // 条件：字内偏移是否为 0（合法时偏移为 0 或 2）
Cat(Fill(16, 0.U), data(15, 0)), // 条件为真（偏移 0）：取低半字 data[15:0]，高 16 位填 0
Cat(Fill(16, 0.U), data(31, 16)) // 条件为假（偏移 2）：取高半字 data[31:16]，高 16 位填 0
), // lhu 分支结束
InstructionsTypeL.lw -> data // lw（funct3=010）：读整个 32 位字，原样输出，无需挑字节也无需扩展
) // 外层键值对表结束：五种 load 全部覆盖
) // MuxLookup 结束：wb_memory_read_data 的 load 整理逻辑完成
}.elsewhen(io.memory_write_enable) { // 否则若是 store 指令（写使能为真）：产生写信号；elsewhen 表示读分支不成立时才看写分支，读优先级高于写——译码保证两者不会同时为真，所以优先级实际不影响正确性
io.memory_bundle.write_data:= io.reg2_data // 先默认写数据为 rs2 的完整 32 位值：sw 直接用它，sb/sh 下面会再覆盖成移位后的版本（后赋值覆盖先赋值）
io.memory_bundle.write_enable:= true.B // 置写使能为真：通知外界内存本周期末真正执行写入，覆盖开头的默认值 false
io.memory_bundle.write_strobe:= VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 先把字节写掩码清零（4 位全假）：下面按 sb/sh/sw 只打开该写的字节位；这行与开头默认值相同，是为了让写分支自成一体、掩码逻辑集中可读
when(io.funct3 === InstructionsTypeS.sb) { // 若是 sb（funct3=000，写一个字节）：只打开目标字节的掩码位，并把数据移位到该字节位置
io.memory_bundle.write_strobe(mem_address_index):= true.B // 打开掩码的第 mem_address_index 位：下标是动态信号，硬件上是译码后只置一位为真，其余三位保持假，于是内存只改这一个字节
io.memory_bundle.write_data:= io.reg2_data(Parameters.ByteBits, 0) << (mem_address_index << log2Up(Parameters.ByteBits).U) // 把要写的字节移到目标位置：左移量 = 偏移乘以 8（偏移左移 3 位即乘 8，log2Up(8)=3）；注：切片 reg2_data(8, 0) 实际取了 9 位而非 8 位（ByteBits=8，多取了 bit8），多出的那一位移位后落在相邻字节位置，但掩码只开放目标字节、不会被写进内存，所以功能上无害，属于代码的小瑕疵，验收时可主动指出
}.elsewhen(io.funct3 === InstructionsTypeS.sh) { // 否则若是 sh（funct3=001，写一个半字）：打开低半或高半的两个掩码位，数据相应移位
when(mem_address_index === 0.U) { // 若字内偏移为 0：写低半字（字节 0 和 1）
for (i <- 0 until Parameters.WordSize / 2) { // Scala 循环在生成电路时展开：i 依次取 0、1（WordSize/2=2，until 不含上界）；这是元程序循环，生成的是两根固定的掩码赋值线，不是硬件里的循环
io.memory_bundle.write_strobe(i):= true.B // 打开掩码第 i 位（i=0 和 1）：低半字的两个字节都要写，掩码为 0011
} // 循环结束：低半字掩码设置完毕
io.memory_bundle.write_data:= io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0) // 写数据取 rs2 低半字放在低位、不移位；注：切片上界是 2*8=16，实际取了 17 位（bit16 多取一位），多出位落在字节 2 位置但掩码未开放该字节，功能无害，同 sb 的小瑕疵
}.otherwise { // 否则（合法 sh 时偏移为 2）：写高半字（字节 2 和 3）；偏移 1/3 的非对齐 sh 也会落入这里按高半字处理，本设计不报异常
for (i <- Parameters.WordSize / 2 until Parameters.WordSize) { // 循环展开：i 依次取 2、3（从 WordSize/2=2 到 WordSize=4 之前）
io.memory_bundle.write_strobe(i):= true.B // 打开掩码第 i 位（i=2 和 3）：高半字的两个字节都要写，掩码为 1100
} // 循环结束：高半字掩码设置完毕
io.memory_bundle.write_data:= io.reg2_data(Parameters.WordSize / 2 * Parameters.ByteBits, 0) << (Parameters // 把 rs2 低半字左移 16 位到高半字位置；表达式跨行书写，移位量在下一行（WordSize/2*ByteBits=16），与掩码 1100 对齐
.WordSize / 2 * Parameters.ByteBits) // 跨行表达式的续行：移位量 16 的后半部分；注：被移位的仍是 17 位切片，多出的 bit16 左移后到 bit32 被 32 位端口截断，同样无害
} // sh 的偏移二选一结束
}.elsewhen(io.funct3 === InstructionsTypeS.sw) { // 否则若是 sw（funct3=010，写整个字）：四个字节全写，数据不移位
for (i <- 0 until Parameters.WordSize) { // 循环展开：i 依次取 0、1、2、3（WordSize=4）
io.memory_bundle.write_strobe(i):= true.B // 打开掩码第 i 位：四位全开，掩码为 1111，整个字都被新数据覆盖
} // 循环结束：sw 掩码设置完毕；write_data 保持上面默认的 rs2 完整值，无需再赋值
} // sb/sh/sw 三分支结束；funct3 为其他编码时掩码保持全假、等于不写，是安全兜底
} // 读/写二分支结束；读写使能都为假时只剩开头默认值，内存不受影响
} // MemoryAccess 模块定义结束
/*
| 操作 | 数据来源 | 字节写掩码 `[3:0]` |
| `sb` | 寄存器低 8 位，移到目标字节 | 根据偏移打开一位 |
| `sh`，偏移 0 | 寄存器低 16 位 | `0011` |
| `sh`，偏移 2 | 寄存器低 16 位左移 16 位 | `1100` |
| `sw` | 寄存器完整 32 位 | `1111` |

补充速记（验收用）：
- 掩码位序与小端序一致：掩码 bit0 对应最低字节 data[7:0]，bit3 对应
最高字节 data[31:24]；sb 偏移 k 就只开掩码 bit k、数据左移 8k 位。
- load 的扩展方式只看 funct3 最高位：lb/lh（0xx 中 000/001）符号扩展，
lbu/lhu（100/101）零扩展，lw（010）整字直通；funct3 的 bit2 正是
“无符号”标志位，这是 RISC-V 编码的规律。
- 本模块没有 MMIO 判断、没有非对齐异常、没有缓存：地址原样外发，
非对齐 lh/sh 被默默按高半字处理，访存一律直达外界内存/外设。
*/
