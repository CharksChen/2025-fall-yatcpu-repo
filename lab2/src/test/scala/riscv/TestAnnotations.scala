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

// 测试仿真选项：是否用 Verilator 后端、是否写 VCD 波形。
// 下面两个 Enabler 按环境自动探测，但当前未启用（见文件末尾）。
// 本文件不是测试用例，而是所有 test(...).withAnnotations(...) 共用的仿真后端配置。
// Verilator 后端把电路编译成 C++ 仿真，速度快但要求本机装有 verilator；VCD 用于看波形。
// lab1/lab2 各有一份相同配置，改一处不会自动同步另一处，验收时别混淆。
package riscv

import chiseltest.{VerilatorBackendAnnotation, WriteVcdAnnotation}
import firrtl.AnnotationSeq

import java.nio.file.{Files, Paths}

// PATH 中找到 verilator 才启用 Verilator 后端（Windows 用 Path 和 ; 分隔）。
// 探测逻辑只查 PATH 目录中是否存在名为 verilator 的文件，不运行它、不验版本。
// 若走这条自动路线且没装 Verilator，annos 为空，chiseltest 会用默认后端。
object VerilatorEnabler {
  val annos: AnnotationSeq = if (sys.env.contains("Path")) {
    if (sys.env.getOrElse("Path", "").split(";").exists(path => {
      Files.exists(Paths.get(path, "verilator"))
    })) {
      Seq(VerilatorBackendAnnotation)
    } else {
      Seq()
    }
  } else {
    if (sys.env.getOrElse("PATH", "").split(":").exists(path => {
      Files.exists(Paths.get(path, "verilator"))
    })) {
      Seq(VerilatorBackendAnnotation)
    } else {
      Seq()
    }
  }
}

// 设了 WRITE_VCD 环境变量才写波形。
// 只看环境变量是否存在，不看它的值：WRITE_VCD=0 也会被当成“要写波形”。
// 写 VCD 便于验收时对照中断/CSR 信号，但长仿真会产生大文件、拖慢运行。
object WriteVcdEnabler {
  val annos: AnnotationSeq = if (sys.env.contains("WRITE_VCD")) {
    Seq(WriteVcdAnnotation)
  } else {
    Seq()
  }
}

// 实际生效的选项：无条件启用 Verilator + 写 VCD，上面的自动探测被注释掉了。
// 【验收重点】实际生效的是下面写死配置：无条件 Verilator + VCD。
// 因此没装 Verilator 的机器跑任何用例都会先在后端启动阶段失败，与被测电路对错无关。
// 上面两个 Enabler 目前是死代码/备用方案，改回自动探测需启用被注释的那行拼接。
object TestAnnotations {
  // val annos = VerilatorEnabler.annos ++ WriteVcdEnabler.annos
  val annos = Seq(VerilatorBackendAnnotation, WriteVcdAnnotation) // enable VCD write by default
}
