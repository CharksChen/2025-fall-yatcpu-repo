// Copyright 2022 hrpccs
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
文件头总览（验收先讲这段）：
[文件角色] 这是 Timer 的单元测试：搭一个包装模块把 Timer 的总线口和 debug 口引出来，
用 poke 模拟 CPU 经 MMIO 写寄存器，用 expect 检查写进去的值。poke 等于给输入加激励，
expect 等于断言输出，clock.step 等于推进一个时钟周期（寄存器在时钟沿提交新值）。
[测什么] 只测两件事：向偏移 0x4 写 limit 等于 0x990315 并读回确认；向偏移 0x8
写 0 关闭 enabled 并确认。TimerTest 检查 MMIO 写 limit 和写 enabled；尚未充分覆盖
计数器到期后的中断信号波形。
[没测什么（老师可能追问，主动说清）] 包装模块根本没有把 signal_interrupt 引出来，
所以到期拉高请求、持续周期数、enabled 关闭后不发请求，这些波形全都没验；MMIO 读口
read_data 也没 expect 过；write_strobe 只 poke 了 0xF 但被测实现并不使用它。
也就是说中断产生逻辑写错，这个测试也可能全绿，验收讲波形要靠自己推 count 到
limit 到 signal_interrupt 到 CLINT 这条链。

[验收问题速答]
1. 为什么写完要 step 才能 expect？答：limit 和 enabled 是寄存器，写数据在时钟沿
才提交，step 之前 debug 口看到的还是旧值。
2. 0x990315 有什么特殊含义？答：没有，就是任选的一个醒目测试值，写什么读回什么
即证明写通路通；它远大于测试期间的 count，不会触发到期清零干扰检查。
3. 偏移 0x4 和完整地址 0x80000004 是什么关系？答：总线译码按高位地址选中 Timer
并剥掉基址，模块内部只看到偏移；软件写完整地址，测试直接 poke 偏移。
*/
package riscv.singlecycle // 测试属于 riscv.singlecycle 包，与 CLINTCSRTest 同包

import chisel3._ // 引入 Chisel 基础构件：Module、Bundle、VecInit、UInt/Bool 字面量
import chiseltest._ // 引入 chiseltest 测试框架：test、poke、expect、clock.step
import org.scalatest.flatspec.AnyFlatSpec // 引入 ScalaTest 的 FlatSpec 风格：behavior of 加 it should
import riscv.{Parameters, TestAnnotations} // 引入全局参数（DataWidth 等于 32 位）和测试注解（仿真后端配置）
import peripheral.{RAMBundle, Timer} // 引入被测 Timer 和它用的总线接口包 RAMBundle（在 peripheral 包）

class TimerTest extends AnyFlatSpec with ChiselScalatestTester { // 测试类：AnyFlatSpec 提供 it should 语法，ChiselScalatestTester 提供 test 方法

// 包装 Timer 使测试直接访问 RAMBundle 和调试端口。
// 注意：包装层没有引出 signal_interrupt，这正是本测试验不到中断波形的结构原因。
class TestTimer extends Module { // 测试包装模块，extends Module 自带 clock/reset 供 chiseltest 驱动；定义在测试类内部
val io = IO(new Bundle { // io 端口包，把需要 poke 和 expect 的信号引出来
val debug_limit = Output(UInt(Parameters.DataWidth)) // 输出，32 位：引出 Timer 的 limit 当前值供 expect
val debug_enabled = Output(Bool()) // 输出，1 位：引出 Timer 的 enabled 当前值供 expect
val bundle = new RAMBundle // 总线接口包：address、write_data、write_enable、write_strobe 输入和 read_data 输出，供测试模拟 MMIO 访问
// 上面空一行是骨架原样，下方是单独引出的写掩码
val write_strobe = Input(UInt(4.W)) // 输入，4 位：单独引出的字节写掩码，测试 poke 0xF；与 bundle 里的 Vec 形式 write_strobe 之间靠下面 VecInit 转换
}) // io 端口包定义结束
val timer = Module(new Timer) // 实例化真实 Timer 模块
io.debug_limit := timer.io.debug_limit // 把 Timer 的 debug_limit 直连引出（:= 在这里是连线）
io.debug_enabled := timer.io.debug_enabled // 把 Timer 的 debug_enabled 直连引出
// 上面空一行是骨架原样，下方接总线
timer.io.bundle <> io.bundle // 【老师可能指着问】 <> 是 Bundle 整体连接：address、write_data、write_enable、read_data 等信号一并接通，方向由 RAMBundle 定义决定
timer.io.bundle.write_strobe := VecInit(io.write_strobe.asBools) // 把 4 位 UInt 掩码转成 Vec of Bool 送进 Timer：asBools 把每一位拆成 Bool，VecInit 把它们组成向量；注意这一行在 <> 之后，覆盖了 <> 对 write_strobe 的连接（Chisel 后赋值覆盖先赋值），所以掩码实际来自单独引出的 io.write_strobe；但 Timer 内部并不使用掩码，此连接只为满足端口完整驱动
} // 包装模块结束；signal_interrupt 没有引出，悬空在包装层内部（输出不接不影响编译）

behavior of "Timer" // 声明被测对象名称，出现在测试报告里
it should "read and write the limit" in { // 唯一用例：读写 limit（名字说 read and write，实际只验写后经 debug 口读回，没验 MMIO read_data）
test(new TestTimer).withAnnotations(TestAnnotations.annos) {c => // 启动仿真，c 是包装模块句柄；withAnnotations 指定仿真后端等配置
// 四字节写掩码 1111，允许写完整 32 位字。
c.io.write_strobe.poke(0xF.U) // 【老师可能指着问】 poke 掩码 0xF 即二进制 1111：4 个字节全写；被测实现忽略掩码整字写入，所以这里 poke 什么都不影响结果，只是按总线习惯给全掩码
c.io.bundle.write_enable.poke(true.B) // 打开写使能：本拍总线在写 Timer（true.B 是布尔常量真）
// 向内部偏移 0x4 写 limit，对应完整映射 0x80000004。
c.io.bundle.address.poke(0x4.U) // 写地址偏移 0x4：选中 limit 寄存器
c.io.bundle.write_data.poke(0x990315.U) // 写数据 0x990315：任选的醒目测试值，无特殊含义；写 limit 的同时实现还会把 count 清零
c.clock.step() // 推进时钟沿：0x990315 提交进 limit 寄存器，count 清零
c.io.bundle.write_enable.poke(false.B) // 关写使能，避免后续周期重复写（false.B 是布尔常量假）
c.clock.step() // 再空转 1 拍：证明 limit 不是一拍就丢的组合值，而是寄存器里存住的值
c.io.debug_limit.expect(0x990315.U) // 【老师可能指着问】 expect debug 口读回 0x990315：证明偏移 0x4 的写通路通、值被寄存器保存；注意走的是 debug 口不是 MMIO read_data，读口本身没被验
c.io.bundle.write_enable.poke(true.B) // 再次打开写使能，准备写 enabled
// 向内部偏移 0x8 写 0 关闭计时器，对应 0x80000008。
c.io.bundle.address.poke(0x8.U) // 写地址偏移 0x8：选中 enabled 开关
c.io.bundle.write_data.poke(0.U) // 写数据 0：实现里 enabled 等于写数据是否非 0，写 0 即关闭
c.clock.step() // 推进时钟沿：enabled 提交为假
c.io.bundle.write_enable.poke(false.B) // 关写使能，写操作结束
c.io.debug_enabled.expect(false.B) // expect debug 口为假：证明偏移 0x8 写 0 能关闭定时器；但没验关闭后 signal_interrupt 是否真的不拉高（该信号根本没引出）
} // 用例仿真块结束
} // 唯一用例结束
} // TimerTest 测试类结束
