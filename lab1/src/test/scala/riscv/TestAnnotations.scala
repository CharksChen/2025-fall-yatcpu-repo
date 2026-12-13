// Copyright 2022 Howard Lau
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

// ============================================================================
// 文件定位：这不是测试用例本身，而是所有 ChiselTest 测试共用的“仿真选项”
//           配置文件。每个测试里写的
//             test(new 某模块).withAnnotations(TestAnnotations.annos) { c => ... }
//           其中的 TestAnnotations.annos 就来自本文件，它决定两件事：
//             (1) 用哪个仿真后端跑硬件（Verilator 还是默认的 Treadle）；
//             (2) 仿真时要不要把波形写成 VCD 文件，方便事后用波形查看器调试。
// 本文件包含三个对象：
//   VerilatorEnabler —— 自动探测本机 PATH 里有没有 verilator，有才启用；
//   WriteVcdEnabler  —— 探测环境变量 WRITE_VCD，有才写波形；
//   TestAnnotations  —— 测试实际取用的 annos（当前是无条件同时启用两者，
//                       上面两个自动探测对象暂时没有被用上，见文件末尾说明）。
// 怎么运行：本文件没有可单独运行的测试类；它随任意一个测试一起编译，例如在
//           lab1 目录下执行 sbt "testOnly riscv.singlecycle.ExecuteTest"，
//           或只编译测试代码 sbt "Test / compile"。
// 可能的验收问题：
//   问：withAnnotations(TestAnnotations.annos) 是干什么的？
//   答：给 ChiselTest 传仿真选项——用 Verilator 后端跑、并写出 VCD 波形。
//   问：为什么要用 Verilator 而不用默认后端？
//   答：Verilator 把硬件编译成 C++ 再仿真，跑整机程序（几万个周期）快得多；
//       代价是本机必须装有 verilator，否则测试会直接失败。
//   问：VCD 波形有什么用？
//   答：记录每个信号随时间的变化，测试失败时可以打开波形逐周期看 PC、
//       控制信号在哪一拍开始出错，是定位硬件 bug 的主要手段。
//   问：VerilatorEnabler 和 WriteVcdEnabler 为什么写了却没用？
//   答：它们是“按环境自动开关”的版本；当前 TestAnnotations.annos 把两个
//       标注写死了（见最后一行），所以这两个对象成了暂时闲置的代码。
// ============================================================================

package riscv // 本文件属于 riscv 包，所以各测试用 import riscv.TestAnnotations 引用它

import chiseltest.{VerilatorBackendAnnotation, WriteVcdAnnotation} // 两个仿真标注：VerilatorBackendAnnotation=改用 Verilator 后端；WriteVcdAnnotation=写出 VCD 波形文件
import firrtl.AnnotationSeq // AnnotationSeq 是标注序列的类型别名（Seq[Annotation]），下面 annos 的类型标注用的就是它

import java.nio.file.{Files, Paths} // JDK 文件工具：Paths 拼路径、Files.exists 判断文件是否存在，用于探测 verilator 是否装在本机

// 对象一：自动探测本机有没有 Verilator，有才返回启用它的标注，否则返回空序列。
// 注意：当前 TestAnnotations 并没有引用它（见文件末尾），它属于预留/闲置代码。
object VerilatorEnabler { // Scala 单例对象：整个程序只有一份，访问方式是 VerilatorEnabler.annos
  // annos 在对象初始化时求值一次：先看环境变量里有没有 Windows 风格的 "Path"，
  // 有就按 Windows 规则（分号分隔）找；没有就按 Unix 规则（冒号分隔的 "PATH"）找。
  val annos: AnnotationSeq = if (sys.env.contains("Path")) { // sys.env 是当前进程的环境变量表；contains("Path") 用来区分是不是 Windows 环境
    if (sys.env.getOrElse("Path", "").split(";").exists(path => { // 取出 Path 的值（取不到给空串），按分号切成一个个目录，再逐个检查
      Files.exists(Paths.get(path, "verilator")) // 在某个目录下拼出名为 verilator 的文件路径，判断它是否存在（存在即说明装了 Verilator）
    })) { // 上面 exists 的结果为真，说明 PATH 里能找到 verilator
      Seq(VerilatorBackendAnnotation) // 返回只含一个标注的序列：告诉 ChiselTest 用 Verilator 后端仿真
    } else{ // PATH 里找不到 verilator 时走这里
      Seq() // 返回空序列：不加任何标注，ChiselTest 退回默认的 Treadle 后端（纯 Scala 仿真，慢但无需外部工具）
    } // 内层 if（Windows 分支的找没找到）结束
  } else { // 没有 "Path" 环境变量，按 Unix/Linux/macOS 处理
    if (sys.env.getOrElse("PATH", "").split(":").exists(path => { // 取 PATH 的值（取不到给空串），Unix 下目录之间用冒号分隔，切开后逐个检查
      Files.exists(Paths.get(path, "verilator")) // 同上：某个目录下存在 verilator 文件即认为已安装
    })) { // exists 为真，说明 Unix 的 PATH 里有 verilator
      Seq(VerilatorBackendAnnotation) // 启用 Verilator 后端
    } else { // Unix 的 PATH 里也没有 verilator
      Seq() // 空序列：用默认 Treadle 后端
    } // 内层 if（Unix 分支的找没找到）结束
  } // 外层 if（Windows 还是 Unix）结束，annos 的值就此确定
} // VerilatorEnabler 对象定义结束

// 对象二：根据环境变量 WRITE_VCD 决定要不要写波形。同样暂时没有被 TestAnnotations 引用。
object WriteVcdEnabler { // 单例对象，访问方式是 WriteVcdEnabler.annos
  // 只要环境里存在名为 WRITE_VCD 的变量（值是什么无所谓），就启用写波形；否则不写。
  // 这样平时跑测试不产生波形文件（省时间省磁盘），需要调试时设个环境变量即可打开。
  val annos: AnnotationSeq = if (sys.env.contains("WRITE_VCD")) { // 检查环境变量 WRITE_VCD 是否存在
    Seq(WriteVcdAnnotation) // 存在：返回写波形标注，仿真会生成 .vcd 文件记录全部信号变化
  } else { // 不存在 WRITE_VCD 时走这里
    Seq() // 空序列：不写波形
  } // if 表达式结束，annos 的值就此确定
} // WriteVcdEnabler 对象定义结束

// 对象三：所有测试真正取用的标注集合。每个测试的
// test(...).withAnnotations(TestAnnotations.annos) 读的就是这里的 annos。
object TestAnnotations { // 单例对象，访问方式是 TestAnnotations.annos
  // val annos = VerilatorEnabler.annos ++ WriteVcdEnabler.annos
  // 上一行是被注释掉的“自动探测版”：++ 把两个对象的标注序列拼接起来，
  // 有 Verilator 才用 Verilator、设了 WRITE_VCD 才写波形。当前没有启用它。
  // 下面这行是实际生效的版本：无条件同时启用 Verilator 后端和写 VCD 波形。
  // 含义与代价：跑任何测试都要求本机装有 verilator（没装会直接报错，而不是
  // 自动退回 Treadle），并且每次仿真都会写波形文件。好处是速度快、失败时
  // 随时有波形可查，验收演示时也方便现场打开波形讲信号变化。
  val annos = Seq(VerilatorBackendAnnotation, WriteVcdAnnotation) // enable VCD write by default（原注释：默认开启 VCD 写波形；同时也默认用 Verilator 后端）
} // TestAnnotations 对象定义结束
