package com.probers.debug.project

import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.i18n.ChipProbeBundle.message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfChipCompatibilityCheckerTest {
    @get:Rule val folder = TemporaryFolder()

    private val f439 = requireNotNull(ProbeRsHardwareOps.parseChipMemoryInfo("STM32F439ZI", """
        STM32F439ZI
        Cores (1):
            - main (Armv7em)
        NVM: 0x08000000..0x08100000 (1.0 MiB)
        NVM: 0x08100000..0x08200000 (1.0 MiB)
        RAM: 0x20000000..0x20030000 (192 KiB)
    """.trimIndent()))
    private val g071 = requireNotNull(ProbeRsHardwareOps.parseChipMemoryInfo("STM32G071GB", """
        STM32G071GB
        Cores (1):
            - main (Armv6m)
        NVM: 0x08000000..0x08020000 (128 KiB)
        RAM: 0x20000000..0x20009000 (36 KiB)
    """.trimIndent()))

    @Test
    fun validatesArmAttributesAndBothLoadAddresses() {
        val elf = folder.newFile("fw-app")
        elf.writeBytes(firmware())
        assertNull(ElfChipCompatibilityChecker.problem(elf, f439, 0))
        assertEquals(message("tier1.elf.arch", "ARM / Armv7E-M / FPU", "STM32G071GB", "main (Armv6m)"),
            ElfChipCompatibilityChecker.problem(elf, g071, 0))
        elf.writeBytes(firmware(machine = 243))
        assertEquals(message("tier1.elf.arch", "RISC-V", "STM32F439ZI", "main (Armv7em)"),
            ElfChipCompatibilityChecker.problem(elf, f439, 0))
        elf.writeBytes(firmware(physical = 0x081ffffe))
        assertEquals(message("tier1.elf.load", "STM32F439ZI", "0x81FFFFE", "0x8200002"),
            ElfChipCompatibilityChecker.problem(elf, f439, 0))
        elf.writeBytes(firmware(virtual = 0x2002fffe))
        assertEquals(message("tier1.elf.memory", "STM32F439ZI", "0x2002FFFE", "0x20030006"),
            ElfChipCompatibilityChecker.problem(elf, f439, 0))
        elf.writeBytes(firmware(physical = 0x080ffffe))
        assertNull(ElfChipCompatibilityChecker.problem(elf, f439, 0))
        elf.writeBytes(byteArrayOf(1, 2))
        assertEquals(message("tier1.elf.invalid", elf.path), ElfChipCompatibilityChecker.problem(elf, f439, 0))
    }

    private fun firmware(machine: Short = 40, physical: Int = 0x08000000,
                         virtual: Int = 0x20010000): ByteArray {
        val data = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        data.putInt(0, 0x464c457f).put(4, 1).put(5, 1).put(6, 1)
        data.putShort(18, machine).putInt(28, 52).putInt(32, 128)
        data.putShort(42, 32).putShort(44, 1).putShort(46, 40).putShort(48, 2)
        data.position(52)
        data.putInt(1).putInt(88).putInt(virtual).putInt(physical).putInt(4).putInt(8)
        data.putInt(172, 0x70000003).putInt(184, 208).putInt(188, 20)
        data.position(208)
        data.put(65).putInt(19).put("aeabi\u0000".toByteArray()).put(1).putInt(9)
        data.put(6).put(13).put(10).put(6)
        return data.array()
    }
}
