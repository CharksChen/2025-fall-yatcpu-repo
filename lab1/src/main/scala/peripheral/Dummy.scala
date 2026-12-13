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
Dummy：一个“永不发起读写”的哑主设备。板级 Top 里每个从设备（Memory、Timer、
UART、字符显示）的 RAMBundle 先接上 Dummy，再在 CPU 访存时按 deviceSelect 把 CPU 总线
接过去。作用是给每个从设备的输入一个确定的安全默认值，避免输入悬空导致 Chisel 报
未初始化/多驱动问题；真正访问时后面 CPU 的连接按“后赋值覆盖先赋值”语义接管。
它用 Flipped(new RAMBundle)：RAMBundle 以从设备视角定义（address 等是 Input、
read_data 是 Output），翻转后 Dummy 侧 address/write_data/write_enable/write_strobe
变成 Output（由 Dummy 驱动），read_data 变成 Input（从设备驱动、Dummy 不用也不驱动）。
可能的验收问题：
Q1：为什么需要 Dummy，不接不行吗？ A：Chisel 要求每个输入都有驱动源；
没被 CPU 选中的外设若不接任何主设备，输入悬空会报错，Dummy 提供安全占位。
Q2：为什么 write_enable 恒为 false？ A：占位主设备绝不能真的写任何外设，
否则会误改 Timer 的 limit 或往 UART 发垃圾字符。
Q3：read_data 为什么不赋值？ A：Flipped 后它是 Dummy 的输入，方向上不归 Dummy 驱动；
从设备照常输出读数据，只是没人使用而已。
*/
package peripheral // 包名：外设包

import chisel3._ // Chisel 本体：Module/Bundle/Flipped/VecInit 等
import riscv.Parameters // 全局参数：WordSize=4（字节通道数）

// A dummy master that never initiates reads or writes
// （原英文注释：一个从不发起读或写的哑主设备。）
class Dummy extends Module { // 哑主设备模块：无参数、无状态、纯组合地输出常量
val io = IO(new Bundle { // 端口定义：只有一个访存总线口
val bundle = Flipped(new RAMBundle) // ★方向翻转：以主设备身份出现——address/write_* 是输出，read_data 是输入（忽略）
}) // IO 定义结束
io.bundle.write_strobe:= VecInit(Seq.fill(Parameters.WordSize)(false.B)) // 字节写掩码 4 位全 0：即使误写也不改任何字节；VecInit 把 Scala Seq 变成硬件 Vec 常量
io.bundle.write_data:= 0.U // 写数据给 0 占位（write_enable 为 0 时本就不会被写入）
io.bundle.write_enable:= false.B // ★写使能恒 0：核心保证——Dummy 永远不真正写从设备
io.bundle.address:= 0.U // 地址给 0 占位：从设备看到的是窗口偏移 0 的读地址，读数据无人使用、无副作用
} // Dummy 结束：注意没有给 read_data 赋值，因为翻转后它是输入，不归本模块驱动
