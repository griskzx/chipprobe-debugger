package com.probers.debug.svd

import com.probers.debug.model.CortexMFaultFlag
import com.probers.debug.model.CortexMFaultReport

object CortexMFaultAnalyzer {
    private const val WORD_MASK = 0xFFFF_FFFFL
    private const val MMARVALID = 0x0080L
    private const val BFARVALID = 0x8000L

    private fun flag(register: String, bit: Int, name: String, title: String, explanation: String) =
        CortexMFaultFlag(register, name, 1L shl bit, title, explanation)

    // Masks use the bit positions in the full 32-bit CFSR for all three subregisters.
    private val cfsrFlags = listOf(
        flag("CFSR", 0, "IACCVIOL", "指令执行权限违规",
            "检查异常栈帧中的 PC、跳转目标以及 MPU 对该地址的执行权限。"),
        flag("CFSR", 1, "DACCVIOL", "数据访问权限违规",
            "结合指令的读写方向检查 MPU 区域和特权级。MMARVALID 置位时可用 MMFAR 定位访问地址。"),
        flag("CFSR", 3, "MUNSTKERR", "异常出栈时违反内存保护",
            "检查 EXC_RETURN 选用的 MSP 或 PSP 及其栈帧所在区域的读权限。"),
        flag("CFSR", 4, "MSTKERR", "异常入栈时违反内存保护",
            "检查异常发生前的栈空间和 MPU 写权限。入栈可能只完成了一部分，请核实栈帧内容。"),
        flag("CFSR", 5, "MLSPERR", "浮点上下文延迟保存时违反内存保护",
            "检查 FPCAR 指向的浮点栈帧是否位于可写的 MPU 区域，并核对异常栈空间。"),
        flag("CFSR", 8, "IBUSERR", "指令取址总线错误",
            "用异常栈帧中的 PC 定位取指地址，检查跳转目标及其所在存储器的映射。"),
        flag("CFSR", 9, "PRECISERR", "精确数据总线错误",
            "反汇编异常栈帧中 PC 指向的访存指令。BFARVALID 置位时，将 BFAR 与指令使用的地址对照。"),
        flag("CFSR", 10, "IMPRECISERR", "非精确数据总线错误",
            "写入可能在指令完成后才报错。回溯异常前的写操作，检查目标地址和外设时钟。"),
        flag("CFSR", 11, "UNSTKERR", "异常出栈时发生总线错误",
            "检查 EXC_RETURN 选用的栈指针以及栈帧所在 RAM 的映射和可读性。"),
        flag("CFSR", 12, "STKERR", "异常入栈时发生总线错误",
            "检查栈边界及 RAM 的可写性。栈帧可能不完整，使用其中的 PC 前请核对其值。"),
        flag("CFSR", 13, "LSPERR", "浮点上下文延迟保存时发生总线错误",
            "核对 FPCAR 指向的保存区和栈边界，确认该段 RAM 可写。"),
        flag("CFSR", 16, "UNDEFINSTR", "未定义指令",
            "反汇编异常栈帧中 PC 指向的指令，核对编译目标架构并检查是否跳入了数据区。"),
        flag("CFSR", 17, "INVSTATE", "处理器执行状态无效",
            "核对间接分支目标的 Thumb 标志位和异常栈帧中 xPSR 的 T 位。"),
        flag("CFSR", 18, "INVPC", "异常返回无效",
            "核对异常处理程序的 EXC_RETURN 值、活动异常及返回栈帧是否一致。"),
        flag("CFSR", 19, "NOCP", "协处理器不可用",
            "反汇编故障指令。若为浮点指令，核对芯片的 FPU、编译目标和 CPACR 访问权限。"),
        flag("CFSR", 20, "STKOF", "栈指针越过硬件下限",
            "在支持栈限检查的内核上，对照当前栈的 MSPLIM 或 PSPLIM 检查栈深度和栈区配置。"),
        flag("CFSR", 24, "UNALIGNED", "未对齐的内存访问",
            "检查故障指令要求的对齐边界、指针值及 CCR.UNALIGN_TRP 设置。"),
        flag("CFSR", 25, "DIVBYZERO", "整数除零",
            "检查故障除法指令的除数寄存器，沿数据来源查找零值，并核对 CCR.DIV_0_TRP。")
    )

    private val hfsrFlags = listOf(
        flag("HFSR", 1, "VECTTBL", "读取异常向量时发生总线错误",
            "检查 VTOR、向量表所在存储区的可读性，以及本次异常对应的表项地址。"),
        flag("HFSR", 30, "FORCED", "可配置故障升级为 HardFault",
            "先查看 CFSR 中的故障位，再核对 SHCSR 中的异常使能和当前异常优先级。"),
        flag("HFSR", 31, "DEBUGEVT", "调试事件触发 HardFault",
            "读取 DFSR 确认调试事件来源，并检查断点指令和调试监视器配置。")
    )

    fun analyze(cfsr: Long, hfsr: Long, mmfar: Long? = null, bfar: Long? = null): CortexMFaultReport {
        val mmfarValid = cfsr and MMARVALID != 0L
        val bfarValid = cfsr and BFARVALID != 0L
        val activeFlags = cfsrFlags.filter { cfsr and it.mask != 0L } +
            hfsrFlags.filter { hfsr and it.mask != 0L }
        val summary = if (activeFlags.isEmpty()) {
            "CFSR 和 HFSR 中没有已识别的故障位置位。"
        } else {
            activeFlags.joinToString("、") { "${it.bitName}（${it.title}）" }
        }
        return CortexMFaultReport(
            cfsr = cfsr and WORD_MASK,
            hfsr = hfsr and WORD_MASK,
            mmfar = if (mmfarValid) mmfar?.and(WORD_MASK) else null,
            bfar = if (bfarValid) bfar?.and(WORD_MASK) else null,
            mmfarValid = mmfarValid,
            bfarValid = bfarValid,
            activeFlags = activeFlags,
            summary = summary
        )
    }
}
