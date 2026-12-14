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
package riscv

import chiseltest.{VerilatorBackendAnnotation, WriteVcdAnnotation}
import firrtl.AnnotationSeq

import java.nio.file.{Files, Paths}

// PATH 中找到 verilator 才启用 Verilator 后端（Windows 用 Path 和 ; 分隔）。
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
object WriteVcdEnabler {
  val annos: AnnotationSeq = if (sys.env.contains("WRITE_VCD")) {
    Seq(WriteVcdAnnotation)
  } else {
    Seq()
  }
}

// 实际生效的选项：无条件启用 Verilator + 写 VCD，上面的自动探测被注释掉了。
object TestAnnotations {
  // val annos = VerilatorEnabler.annos ++ WriteVcdEnabler.annos
  val annos = Seq(VerilatorBackendAnnotation, WriteVcdAnnotation) // enable VCD write by default
}
