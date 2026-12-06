package com.probers.debug.model

enum class SvdAccess {
    READ_ONLY,
    WRITE_ONLY,
    READ_WRITE,
    WRITE_ONCE,
    READ_WRITE_ONCE;

    val isReadable: Boolean
        get() = this != WRITE_ONLY && this != WRITE_ONCE

    val isWritable: Boolean
        get() = this != READ_ONLY
}

enum class SvdReadAction {
    NONE,
    CLEAR,
    SET,
    MODIFY,
    MODIFY_EXTERNAL
}

data class SvdEnumeratedValue(
    val name: String,
    val value: Long,
    val description: String = ""
)

data class SvdField(
    val name: String,
    val description: String = "",
    val bitOffset: Int,
    val bitWidth: Int,
    val access: SvdAccess? = null,
    val enumeratedValues: List<SvdEnumeratedValue> = emptyList()
) {
    val bitRangeLabel: String
        get() = if (bitWidth <= 1) "[$bitOffset]" else "[${bitOffset + bitWidth - 1}:$bitOffset]"

    val bitMask: Long
        get() = if (bitWidth >= 64) -1L else ((1L shl bitWidth) - 1L)

    fun extract(registerValue: Long): Long =
        (registerValue ushr bitOffset) and bitMask

    fun apply(registerValue: Long, fieldValue: Long): Long {
        val cleared = registerValue and (bitMask shl bitOffset).inv()
        val inserted = (fieldValue and bitMask) shl bitOffset
        return cleared or inserted
    }

    fun decodeEnum(registerValue: Long): SvdEnumeratedValue? {
        val v = extract(registerValue)
        return enumeratedValues.firstOrNull { it.value == v }
    }
}

data class SvdRegister(
    val name: String,
    val displayName: String = name,
    val description: String = "",
    val addressOffset: Long,
    val sizeBits: Int = 32,
    val access: SvdAccess = SvdAccess.READ_WRITE,
    val resetValue: Long? = null,
    val readAction: SvdReadAction = SvdReadAction.NONE,
    val fields: List<SvdField> = emptyList()
) {
    val hasReadSideEffects: Boolean
        get() = readAction != SvdReadAction.NONE

    val byteSize: Int
        get() = ((sizeBits + 7) / 8).coerceAtLeast(1)
}

data class SvdPeripheral(
    val name: String,
    val groupName: String? = null,
    val description: String = "",
    val baseAddress: Long,
    val derivedFrom: String? = null,
    val registers: List<SvdRegister> = emptyList()
) {
    fun absoluteAddress(register: SvdRegister): Long = baseAddress + register.addressOffset
}

data class SvdDevice(
    val name: String,
    val description: String = "",
    val peripherals: List<SvdPeripheral>
)

enum class FaultSeverity {
    CRITICAL,
    WARNING,
    INFO
}

data class CortexMFaultFlag(
    val registerName: String,
    val bitName: String,
    val mask: Long,
    val title: String,
    val explanation: String,
    val severity: FaultSeverity = FaultSeverity.CRITICAL
)

data class CortexMFaultReport(
    val cfsr: Long,
    val hfsr: Long,
    val mmfar: Long?,
    val bfar: Long?,
    val mmfarValid: Boolean,
    val bfarValid: Boolean,
    val activeFlags: List<CortexMFaultFlag>,
    val summary: String
) {
    companion object {
        const val CFSR_ADDRESS: Long = 0xE000ED28L
        const val HFSR_ADDRESS: Long = 0xE000ED2CL
        const val MMFAR_ADDRESS: Long = 0xE000ED34L
        const val BFAR_ADDRESS: Long = 0xE000ED38L
    }
}
