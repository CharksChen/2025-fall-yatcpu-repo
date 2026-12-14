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

// 测试仿真选项：是否启用 Verilator 后端、是否写 VCD 波形文件。
package riscv

import chiseltest.{VerilatorBackendAnnotation, WriteVcdAnnotation}
import firrtl.AnnotationSeq

import java.nio.file.{Files, Paths}

// 在 PATH 中找到 verilator 可执行文件才启用 Verilator 后端（Windows 用 Path/; 分隔，其余用 PATH/:）
object VerilatorEnabler {
  val annos: AnnotationSeq = if (sys.env.contains("Path")) {
    if (sys.env.getOrElse("Path", "").split(";").exists(path => {
      Files.exists(Paths.get(path, "verilator"))
    })) {
      Seq(VerilatorBackendAnnotation)
    } else{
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

// 设了环境变量 WRITE_VCD 才写 VCD 波形
object WriteVcdEnabler {
  val annos: AnnotationSeq = if (sys.env.contains("WRITE_VCD")) {
    Seq(WriteVcdAnnotation)
  } else {
    Seq()
  }
}

// 各测试统一用的注解；当前写死为 Verilator + 写 VCD，上面两个自动探测并未启用
object TestAnnotations {
  // val annos = VerilatorEnabler.annos ++ WriteVcdEnabler.annos
  val annos = Seq(VerilatorBackendAnnotation, WriteVcdAnnotation)
}
