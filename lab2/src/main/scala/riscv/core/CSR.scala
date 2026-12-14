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
CSR 寄存器组：独立编址的控制状态寄存器，与普通 x0..x31 无关。
数据流：读旧值给 EX/WB → EX 算新值 → 本拍新状态前递给 CLINT → CLINT 直写或普通写提交。
接口：普通通路入 ID 给的读/写地址与写使能、EX 算好的新值，出旧值给 EX/WB；
直连束与 CLINT 双向交换状态与直写数据；另有一路 debug 读口供测试观察。
邻居：ID 决定访问哪个 CSR，EX 决定写入什么新值，WB 把旧值写回 rd，
CLINT 在 trap/mret 时绕过普通通路直写 mstatus/mepc/mcause。
读是组合的（当拍出旧值），写在时钟沿提交；本拍新值经前递让 CLINT 立刻看见。
验收问：CSR 和通用寄存器有什么本质区别？
答：通用寄存器是程序数据的暂存区，CSR 是控制状态——中断开关、处理入口、
返回地址、陷入原因都在这里，改错一位程序控制流就全乱。
*/
package riscv.core

import chisel3._
import chisel3.util._
import riscv.Parameters


// 七个 CSR 的 12 位编号按 RISC-V 机器模式规范：mstatus(0x300) 全局状态，
// mie(0x304) 局部中断使能，mtvec(0x305) trap 入口，mscratch(0x340) 暂存，
// mepc(0x341) 返回地址，mcause(0x342) 陷入原因，cycle/cycleh 只读计数。
// 编号不是随便编的：软件用 csrrw 等指令按这些编号访问，硬件必须对上。
// CSR 地址（12 位）：mstatus 全局中断使能、mie 局部使能、mtvec 处理入口、
// mepc 返回 PC、mcause 陷阱原因、cycle 周期计数（只读）。
object CSRRegister {
  val MSTATUS = 0x300.U(Parameters.CSRRegisterAddrWidth)
  val MIE = 0x304.U(Parameters.CSRRegisterAddrWidth)
  val MTVEC = 0x305.U(Parameters.CSRRegisterAddrWidth)
  val MSCRATCH = 0x340.U(Parameters.CSRRegisterAddrWidth)
  val MEPC = 0x341.U(Parameters.CSRRegisterAddrWidth)
  val MCAUSE = 0x342.U(Parameters.CSRRegisterAddrWidth)
  val CycleL = 0xc00.U(Parameters.CSRRegisterAddrWidth)
  val CycleH = 0xc80.U(Parameters.CSRRegisterAddrWidth)
}

// 【重点】本模块是 lab2 学生填写部分：寄存器组本体、前递、双写通路优先级。
// 结构分四块：状态寄存器、组合读口、给 CLINT 的前递、两条写通路。
class CSR extends Module {
  val io = IO(new Bundle {
    // 普通通路信号命名带来源后缀：_id 表示 ID 产生（地址与使能），
    // _ex 表示 EX 产生（新值数据）；读地址与写地址通常相同，
    // 因为一条 CSR 指令读旧值、写新值针对的是同一个 CSR。
    val reg_read_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val reg_write_enable_id= Input(Bool())
    val reg_write_address_id = Input(UInt(Parameters.CSRRegisterAddrWidth))
    val reg_write_data_ex= Input(UInt(Parameters.DataWidth))
    val debug_reg_read_address = Input(UInt(Parameters.CSRRegisterAddrWidth))

    // reg_read_data 是旧值出口（给 EX 算新值、给 WB 写回 rd），
    // debug 口独立一路只读观察，两路读互不干扰、可同时读不同地址。
    val debug_reg_read_data = Output(UInt(Parameters.DataWidth))
    val reg_read_data = Output(UInt(Parameters.DataWidth))

    // Flipped 把直连束方向翻转：对 CLINT 是输入的状态（mstatus 等）
    // 在这里是输出，对 CLINT 是输出的直写数据在这里是输入，
    // 这样 CPU 里一行 <> 就能把两侧对接。
    // Flipped：方向与 CLINT 侧相反——状态读出是输出、直写数据是输入。
    val clint_access_bundle = Flipped(new CSRDirectAccessBundle)
  })

  // 状态寄存器全部复位为 0：尤其 mstatus.MIE=0 表示上电默认关中断，
  // 软件必须先写 mtvec 设好处理入口、再开 MIE，中断才会被接纳；
  // 顺序反了可能在入口未设时就跳到地址 0。mie/mscratch 本实现只存不用：
  // CLINT 不逐位查 mie，mscratch 留给处理程序保存现场时用。
  // mstatus bit3=MIE（全局中断使能），bit7=MPIE（保存进 trap 前的 MIE）。
  val mstatus = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mie = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mtvec = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mscratch = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mepc = RegInit(UInt(Parameters.DataWidth), 0.U)
  val mcause = RegInit(UInt(Parameters.DataWidth), 0.U)
  // cycles 每拍自增一，cycle 读低 32 位、cycleh 读高 32 位，
  // 软件读两次拼出 64 位周期数测性能；它没有写通路，写它不生效。
  // 64 位周期计数器，cycle/cycleh 分别读低/高 32 位。
  val cycles = RegInit(UInt(64.W), 0.U)
  // regLUT 是“地址到寄存器”的查找表，读口与 debug 口共用同一张表，
  // 保证两处读到的映射一致；表里没有的地址 MuxLookup 默认读 0，
  // 不抛异常——教学实现不做非法 CSR 访问的陷阱处理。
  val regLUT =
    IndexedSeq(
      CSRRegister.MSTATUS -> mstatus,
      CSRRegister.MIE -> mie,
      CSRRegister.MTVEC -> mtvec,
      CSRRegister.MSCRATCH -> mscratch,
      CSRRegister.MEPC -> mepc,
      CSRRegister.MCAUSE -> mcause,
      CSRRegister.CycleL -> cycles(31, 0),
      CSRRegister.CycleH -> cycles(63, 32),
    )
  // 计数器无条件自增，不受任何使能控制；与写通路无关，
  // 所以放在读口之前单独一句，时钟沿更新、读到的是当前拍的值。
  cycles := cycles + 1.U

  // 两个读口都是组合 MuxLookup：地址一变数据立刻变，单周期内
  // ID 给地址、EX/WB 当拍就用旧值，不需要等时钟沿。
  // 组合读：普通读口给 EX/WB 取旧值，debug 口供测试观察；未实现地址读 0。
  io.reg_read_data := MuxLookup(io.reg_read_address_id, 0.U, regLUT)
  io.debug_reg_read_data := MuxLookup(io.debug_reg_read_address, 0.U,regLUT)

  // 实验留白：CLINT应看到CPU本拍将生效的CSR状态。特别是CSR指令同拍清除MIE时，不能再按旧状态响应中断。注意组合前递与避免反馈环。
  //lab2(CLINTCSR)
  //what data should be passed from csr to clint (Note: what should clint see is the next state of the CPU)
  // 【重点】前递（forwarding）解决同拍读写冲突：CSR 指令本拍写 mstatus
  // 清 MIE 时，寄存器要到时钟沿才更新，但 CLINT 本拍就要判断接不接中断；
  // 若 CLINT 看旧值，就会把软件刚关掉的中断又接纳进来。
  // 所以送 CLINT 的四个状态都过一层 Mux：本拍普通写正命中该寄存器时
  // 直接转发 EX 的新值，否则用寄存器现值。只前递这四个，
  // 因为 CLINT 只关心 mstatus/mtvec/mcause/mepc，mie/mscratch 它不看。
  // 老师可能问：前递和直写是一回事吗？答：不是，前递是读方向的
  // “提前看见新值”，直写是写方向的“trap 时硬件直接改寄存器”。
  // 【重点】本拍状态前递：CSR 指令本拍写某寄存器时，CLINT 看到 EX 算出的新值而非
  // 寄存器旧值——如本拍清 MIE 能立刻阻止硬件中断，不必等下一拍寄存器更新。

  // mstatus 前递最关键：本拍 csrrc 清 MIE 能立刻挡住硬件中断，
  // 本拍 csrrs 开 MIE 也能立刻放行，语义与软件预期一致。
  io.clint_access_bundle.mstatus := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MSTATUS),
    io.reg_write_data_ex,
    mstatus
  )

  // mtvec 前递：本拍刚写好处理入口又恰好来中断，trap 目标用新入口，
  // 不会跳到旧的（可能是 0 的）地址。
  io.clint_access_bundle.mtvec := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MTVEC),
    io.reg_write_data_ex,
    mtvec
  )

  // mcause/mepc 同样前递：mret 分支要把两者原样回写，
  // 若本拍软件刚改过它们，CLINT 看到和回写的都应是新值而非旧值。
  io.clint_access_bundle.mcause := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MCAUSE),
    io.reg_write_data_ex,
    mcause
  )

  io.clint_access_bundle.mepc := Mux(
    io.reg_write_enable_id &&
      (io.reg_write_address_id === CSRRegister.MEPC),
    io.reg_write_data_ex,
    mepc
  )
  
  

  // 【重点】写通路优先级：CLINT 直写 > 普通 CSR 指令写（对这三个寄存器）。
  // when/elsewhen 保证同拍只走一条：trap/mret 发生时，硬件保存现场的
  // 写入不能被当前指令的 CSR 写覆盖；反过来无 trap 时普通写正常提交。
  // 例：ecall 那拍若指令本身也想写 mstatus（实际 ecall 的 funct3=0、
  // 普通写使能本就不开），直写仍优先，现场保存不会被冲掉。
  // 老师可能问：为什么直写只管三个寄存器？答：trap 现场只需要改
  // mstatus（开关备份）、mepc（返回地址）、mcause（原因），
  // mtvec/mie/mscratch 在陷入时保持不变，软件自己维护。
  // 【重点】两条写通路：CLINT 直写优先，trap/mret 时同拍改 mstatus/mepc/mcause；
  // 普通 CSR 指令写这三个寄存器只在 CLINT 不直写时生效（when/elsewhen 互斥）。
  // 直写分支：三个寄存器同拍一起更新，与 PC 改道在同一时钟沿生效，
  // 下一拍处理程序看到的就是完整一致的现场，不会出现改一半的状态。
  when(io.clint_access_bundle.direct_write_enable) {
    mstatus := io.clint_access_bundle.mstatus_write_data
    mepc := io.clint_access_bundle.mepc_write_data
    mcause := io.clint_access_bundle.mcause_write_data
  // 普通写分支：按地址选一个寄存器写入 EX 的新值，一拍至多写一个；
  // 地址不在这三个之列时本分支什么都不写，交给下面第二组写通路。
  }.elsewhen(io.reg_write_enable_id) {
    when(io.reg_write_address_id === CSRRegister.MSTATUS) {
      mstatus := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MEPC) {
      mepc := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MCAUSE) {
      mcause := io.reg_write_data_ex
    }
  }

  // 第二组写通路与直写并行独立：mie/mtvec/mscratch 不参与 trap 现场，
  // 即使同拍发生 trap，软件对它们的写也照常提交、互不冲突；
  // 拆成两组 when 正是为了让这三个寄存器不受直写优先级影响。
  // cycle/cycleh 两组都不在，所以只读，写它们被静默忽略。
  // mie/mtvec/mscratch 不在 CLINT 直写范围内，单独走普通写通路。
  when(io.reg_write_enable_id) {
    when(io.reg_write_address_id === CSRRegister.MIE) {
      mie := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MTVEC){
      mtvec := io.reg_write_data_ex
    }.elsewhen(io.reg_write_address_id === CSRRegister.MSCRATCH) {
      mscratch := io.reg_write_data_ex
    }
  }


}
