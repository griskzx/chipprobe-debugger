package com.probers.debug.project

import com.intellij.execution.ExecutionException
import com.probers.debug.cli.ProbeRsCustomTargetManager
import com.probers.debug.cli.ProbeRsCustomTargetManager.TargetScope
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.run.ProbeLaunchGuard
import com.probers.debug.ui.ChipSearchField
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Verifies custom `probe-rs` target YAML parsing, synthesis from `.FLM` algorithm fragments,
 * P0 pre-launch ELF validation with non-built-in chips, collection discovery, and custom variant
 * ordering in [ChipSearchField].
 */
class ProbeRsCustomTargetTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val completeArmYaml = """
        name: CustomMcuFamily
        variants:
          - name: MY_MCU_64K
            cores:
              - name: main
                type: armv6m
                core_access_options: !Arm
                  ap: !v1 0
            memory_map:
              - !Nvm
                name: FLASH
                range:
                  start: 0x08000000
                  end: 0x08010000
                cores:
                  - main
              - !Ram
                name: SRAM
                range:
                  start: 0x20000000
                  end: 0x20004000
                cores:
                  - main
            flash_algorithms:
              - my_mcu_flash
          - name: MY_MCU_128K
            cores:
              - name: main
                type: armv6m
                core_access_options: !Arm
                  ap: !v1 0
            memory_map:
              - !Nvm
                range: 0x08000000..0x08020000
              - !Ram
                range: { start: 0x20000000, end: 0x20008000 }
            flash_algorithms:
              - my_mcu_flash
        flash_algorithms:
          - name: my_mcu_flash
            description: Custom 64/128K Flash
            default: true
            instructions: AAAA
            flash_properties:
              address_range:
                start: 0x08000000
                end: 0x08020000
              page_size: 0x400
    """.trimIndent()

    @Test
    fun parsesVariantsCoresMemoryRangesAndWarningsAcrossAllRangeSyntaxes() {
        val yamlFile = temp.newFile("custom_mcu.yaml").apply { writeText(completeArmYaml) }
        val parsed = requireNotNull(ProbeRsTargetYamlParser.parseFile(yamlFile))

        assertEquals("CustomMcuFamily", parsed.familyName)
        assertEquals(listOf("MY_MCU_64K", "MY_MCU_128K"), parsed.variants.map { it.name })
        assertTrue(parsed.warningsFor(parsed.variants[0]).isEmpty())
        assertTrue(parsed.warningsFor(parsed.variants[1]).isEmpty())

        val mem64 = requireNotNull(parsed.toChipMemoryInfo("my_mcu_64k"))
        assertEquals("MY_MCU_64K", mem64.chipName)
        assertEquals(listOf("main (Armv6m)"), mem64.cores)
        assertEquals(0x10000L, mem64.totalFlashBytes)
        assertEquals(0x4000L, mem64.totalRamBytes)

        val mem128 = requireNotNull(parsed.toChipMemoryInfo("MY_MCU_128K"))
        assertEquals(0x20000L, mem128.totalFlashBytes)
        assertEquals(0x8000L, mem128.totalRamBytes)

        // Missing flash_algorithms and RAM produce clear non-blocking warnings.
        val minimal = ProbeRsTargetYamlParser.parse(
            """
            name: IncompleteFamily
            variants:
              - name: BARE_CHIP
                cores:
                  - name: main
                    type: riscv
            """.trimIndent()
        )
        val warnings = minimal.warningsFor()
        assertTrue(ProbeRsTargetYamlParser.WarningKind.MISSING_RAM in warnings)
        assertTrue(ProbeRsTargetYamlParser.WarningKind.MISSING_NVM in warnings)
        assertTrue(ProbeRsTargetYamlParser.WarningKind.MISSING_FLASH_ALGORITHM in warnings)
    }

    @Test
    fun extractsTargetGenElfOutputAndSynthesizesRoundTripChipFamilyYaml() {
        val fakeTargetGenOutput = """
            WARN some diagnostic line before yaml
            name: custom_flm_algo
            description: Demo Flash Algorithm
            instructions: AQIDBA==
            pc_init: 0x1
            flash_properties:
              address_range:
                start: 0x08000000
                end: 0x08010000
              page_size: 0x400
        """.trimIndent()

        val extracted = requireNotNull(ProbeRsTargetYamlParser.extractFlashAlgorithmFromTargetGenElf(fakeTargetGenOutput))
        assertEquals("custom_flm_algo", extracted.name)
        assertEquals(0x08000000L, extracted.startAddress)
        assertEquals(0x08010000L, extracted.endAddress)
        assertEquals(0x10000L, extracted.sizeBytes)
        assertEquals(0x400L, extracted.pageSize)

        val synthesized = ProbeRsTargetYamlParser.synthesizeTargetYaml(
            chipName = "CUSTOM_G0_64K",
            familyName = "CUSTOM_G0",
            coreArch = ProbeRsTargetYamlParser.CustomCoreArchitecture.ARMV6M,
            flashStart = 0x08000000L,
            flashSizeBytes = 0x10000L,
            ramStart = 0x20000000L,
            ramSizeBytes = 0x5000L,
            algorithm = extracted
        )
        val reparsed = ProbeRsTargetYamlParser.parse(synthesized)
        assertEquals("CUSTOM_G0", reparsed.familyName)
        assertEquals(listOf("CUSTOM_G0_64K"), reparsed.variants.map { it.name })
        assertTrue(reparsed.warningsFor().isEmpty())
        val info = requireNotNull(reparsed.toChipMemoryInfo("CUSTOM_G0_64K"))
        assertEquals(listOf("main (Armv6m)"), info.cores)
        assertEquals(0x10000L, info.totalFlashBytes)
        assertEquals(0x5000L, info.totalRamBytes)
    }

    @Test
    fun parsesSerdeYamlZeroIndentSequencesAndMultiRamRegions() {
        val serdeYaml = """
            # Generated with target-gen 0.31.0
            name: THD89
            variants:
            - name: THD89-E512
              cores:
              - name: main
                type: armv6m
                core_access_options: !Arm
                  ap: !v1 0
              memory_map:
              - !Nvm
                name: NVM
                range: {start: 0x0C000000, end: 0x0C080000}
                cores: [main]
                access: {read: true, write: true, execute: true, boot: true}
              - !Ram
                name: RAM0
                range: {start: 0x20000000, end: 0x20002800}
                cores: [main]
              - !Ram
                name: RAM1
                range: {start: 0x20100000, end: 0x20101000}
                cores: [main]
              - !Ram
                name: RF_RAM
                range: {start: 0x20200000, end: 0x20200100}
                cores: [main]
              flash_algorithms:
              - thd89_nvm
            flash_algorithms:
            - name: thd89_nvm
              description: THD89 512kB nvm
              default: true
              instructions: ACBwRw==
              flash_properties:
                address_range:
                  start: 0xc000000
                  end: 0xc080000
                page_size: 0x100
              cores:
              - main
        """.trimIndent()

        val parsed = ProbeRsTargetYamlParser.parse(serdeYaml)
        assertEquals("THD89", parsed.familyName)
        assertEquals(listOf("THD89-E512"), parsed.variants.map { it.name })
        assertEquals(1, parsed.flashAlgorithms.size)
        assertEquals("thd89_nvm", parsed.flashAlgorithms.single().name)
        assertTrue("Expected zero warnings for complete serde_yaml target", parsed.warningsFor().isEmpty())

        val info = requireNotNull(parsed.toChipMemoryInfo("THD89-E512"))
        assertEquals(listOf("main (Armv6m)"), info.cores)
        assertEquals(0x80000L, info.totalFlashBytes)
        assertEquals(3, info.ramRegions.size)
        assertEquals(0x2800L + 0x1000L + 0x100L, info.totalRamBytes)
    }

    @Test
    fun extractsFlashAlgorithmFromTargetGenChipFamilySkeletonOutputAndStripsFooter() {
        val skeletonOutput = """
            name: <family name>
            variants:
            - name: <chip name>
              cores:
              - name: main
                type: armv6m
                core_access_options: !Arm
                  ap: !v1 0
              memory_map:
              - !Nvm
                range:
                  start: 0x0
                  end: 0x2000
                cores:
                - main
              - !Ram
                range:
                  start: 0x10000
                  end: 0x20000
                cores:
                - main
                access:
                  boot: true
              flash_algorithms:
              - thd89_fls
            flash_algorithms:
            - name: thd89_fls
              description: THD89 512kB nvm
              default: true
              instructions: ACBwRw==
              pc_init: 0x1
              pc_uninit: 0x5
              pc_program_page: 0x3b
              pc_erase_sector: 0xd
              data_section_offset: 0x94
              flash_properties:
                address_range:
                  start: 0xc000000
                  end: 0xc080000
                page_size: 0x100
                sectors:
                - size: 0x200
                  address: 0x0
              cores:
              - main

            Finished in 583.5µs
        """.trimIndent()

        val extracted = requireNotNull(ProbeRsTargetYamlParser.extractFlashAlgorithmFromTargetGenElf(skeletonOutput))
        assertEquals("thd89_fls", extracted.name)
        assertEquals(0x0c000000L, extracted.startAddress)
        assertEquals(0x0c080000L, extracted.endAddress)
        assertEquals(0x80000L, extracted.sizeBytes)
        assertEquals(0x100L, extracted.pageSize)
        assertFalse("Extracted block must not embed ChipFamily variants", extracted.rawYamlBlock.contains("variants:"))
        assertFalse("Extracted block must not embed CLI footer", extracted.rawYamlBlock.contains("Finished in"))

        val synthesized = ProbeRsTargetYamlParser.synthesizeTargetYaml(
            chipName = "THD89",
            familyName = "THD89",
            coreArch = ProbeRsTargetYamlParser.CustomCoreArchitecture.ARMV6M,
            flashStart = 0x0C000000L,
            flashSizeBytes = 0x80000L,
            ramStart = 0x20000000L,
            ramSizeBytes = 0x5000L,
            algorithm = extracted
        )
        assertFalse(synthesized.contains("<family name>"))
        assertFalse(synthesized.contains("Finished in"))
        val reparsed = ProbeRsTargetYamlParser.parse(synthesized)
        assertEquals(listOf("THD89"), reparsed.variants.map { it.name })
        assertEquals(listOf("thd89_fls"), reparsed.variants.single().flashAlgorithmNames)
        assertEquals(listOf("thd89_fls"), reparsed.flashAlgorithms.map { it.name })
        assertTrue(reparsed.warningsFor().isEmpty())
    }

    @Test
    fun parsesTargetGenPackGenericWritableRamAndExtractsOnlyReportedPackOutputs() {
        val packYaml = """
            name: THD89_Pack
            generated_from_pack: true
            pack_file_release: 1.0.0
            variants:
            - name: THD89-PACK512
              cores:
              - name: main
                type: armv6m
              memory_map:
              - !Nvm
                name: IROM1
                range:
                  start: 0xc000000
                  end: 0xc080000
                cores:
                - main
                access:
                  write: false
                  boot: true
              - !Ram
                name: IRAM1
                range:
                  start: 0x20000000
                  end: 0x20002800
                cores:
                - main
              - !Generic
                name: IRAM2
                range:
                  start: 0x20100000
                  end: 0x20101000
                cores:
                - main
                access:
                  execute: false
              - !Generic
                name: ROM_TABLE
                range:
                  start: 0x1fff0000
                  end: 0x1fff1000
                access:
                  write: false
              flash_algorithms:
              - thd89_fls
            flash_algorithms:
            - name: thd89_fls
              default: true
              instructions: ACBwRw==
        """.trimIndent()

        val outDir = temp.newFolder("pack_out")
        File(outDir, "AAA_preexisting.yaml").writeText(completeArmYaml)
        val generatedFile = File(outDir, "THD89_Pack.yaml").apply { writeText(packYaml) }

        val reported = ProbeRsCustomTargetManager.extractReportedYamlFiles(
            "Generated 1 target definition(s):\n\t${generatedFile.absolutePath}\nFinished in 9.1ms\n",
            outDir
        )
        assertEquals(listOf(generatedFile.absoluteFile.normalize()), reported)

        val parsed = requireNotNull(ProbeRsTargetYamlParser.parseFile(generatedFile))
        assertTrue(parsed.warningsFor().isEmpty())
        val info = requireNotNull(parsed.toChipMemoryInfo("THD89-PACK512"))
        assertEquals(0x80000L, info.totalFlashBytes)
        // IRAM1 (10 KiB) + writable !Generic IRAM2 (4 KiB); read-only ROM_TABLE is excluded.
        assertEquals(2, info.ramRegions.size)
        assertEquals(0x2800L + 0x1000L, info.totalRamBytes)

        // ELF placing a runtime segment in !Generic IRAM2 passes ProbeLaunchGuard cleanly.
        val iram2Elf = writeMinimalElf(temp.newFile("iram2.elf"), eMachine = 40, paddr = 0x0c000000, vaddr = 0x20100bc0, size = 0x340)
        ProbeLaunchGuard.validateFirmware(
            ProbeRsLaunchSettings(
                chip = "THD89-PACK512",
                programBinary = iram2Elf.absolutePath,
                chipDescriptionPath = generatedFile.absolutePath,
                probeRsExecutable = "/nonexistent/probe-rs"
            )
        )
    }

    @Test
    fun launchGuardValidatesElfAgainstCustomYamlAndNeverBlocksNonStandardYaml() {
        val yamlFile = temp.newFile("my_custom_target.yaml").apply { writeText(completeArmYaml) }
        val validArmElf = writeMinimalElf(temp.newFile("valid_arm.elf"), eMachine = 40, paddr = 0x08000000, vaddr = 0x08000000, size = 0x100)
        val wrongRiscvElf = writeMinimalElf(temp.newFile("wrong_rv.elf"), eMachine = 243, paddr = 0x08000000, vaddr = 0x08000000, size = 0x100)

        // 1. Valid ARM ELF + non-built-in chip with custom YAML passes pre-launch validation cleanly.
        val validSettings = ProbeRsLaunchSettings(
            chip = "MY_MCU_64K",
            programBinary = validArmElf.absolutePath,
            chipDescriptionPath = yamlFile.absolutePath,
            probeRsExecutable = "/nonexistent/probe-rs"
        )
        ProbeLaunchGuard.validateFirmware(validSettings)

        // 2. Also resolves custom YAML via PROBE_RS_CHIP_DESCRIPTION_PATH env variable.
        val envSettings = ProbeRsLaunchSettings(
            chip = "MY_MCU_64K",
            programBinary = validArmElf.absolutePath,
            envVars = mapOf("PROBE_RS_CHIP_DESCRIPTION_PATH" to yamlFile.absolutePath),
            probeRsExecutable = "/nonexistent/probe-rs"
        )
        ProbeLaunchGuard.validateFirmware(envSettings)

        // 3. Incompatible architecture (RISC-V ELF on ARMv6-M custom YAML) is still caught accurately.
        val mismatchedSettings = validSettings.copy(programBinary = wrongRiscvElf.absolutePath)
        val mismatchErr = try {
            ProbeLaunchGuard.validateFirmware(mismatchedSettings)
            null
        } catch (e: ExecutionException) {
            e
        }
        assertNotNull("Architecture mismatch should still fail validation for custom YAML targets", mismatchErr)

        // 4. Non-standard/minimal YAML without memory_map does NOT block launch with tier1.chip.info.
        val minimalYaml = temp.newFile("minimal.yaml").apply { writeText("name: MinimalOnly\n") }
        ProbeLaunchGuard.validateFirmware(
            validSettings.copy(chip = "UNLISTED_SPECIAL", chipDescriptionPath = minimalYaml.absolutePath)
        )

        // 5. Direct getChipMemoryInfo uses custom YAML when supplied.
        val memInfo = ProbeRsHardwareOps.getChipMemoryInfo(
            chipName = "MY_MCU_64K",
            probeRsExecutable = "/nonexistent/probe-rs",
            chipDescriptionPath = yamlFile.absolutePath
        )
        assertNotNull(memInfo)
        assertEquals(0x10000L, memInfo!!.totalFlashBytes)
    }

    @Test
    fun discoversProjectGlobalAndActiveCollectionEntriesAndPrependsCustomSearchTargets() {
        val projectDir = temp.newFolder("demo_proj")
        val globalDir = temp.newFolder("global_targets")
        val projectTargets = ProbeRsCustomTargetManager.projectTargetsDir(projectDir.path)!!.apply { mkdirs() }
        val projYaml = File(projectTargets, "proj_mcu.yaml").apply { writeText(completeArmYaml) }
        val globalYaml = File(globalDir, "global_mcu.yaml").apply {
            writeText(completeArmYaml.replace("CustomMcuFamily", "GlobalFamily").replace("MY_MCU_64K", "GLOBAL_CHIP_1"))
        }

        val entries = ProbeRsCustomTargetManager.discoverCollection(
            projectBasePath = projectDir.path,
            activeYamlPaths = listOf(projYaml.path),
            globalDirOverride = globalDir
        )
        assertEquals(2, entries.size)
        assertEquals(TargetScope.ACTIVE, entries[0].scope)
        assertEquals(TargetScope.GLOBAL, entries[1].scope)
        assertEquals(".idea/chipprobe/targets/proj_mcu.yaml", ProbeRsCustomTargetManager.formatStoredPath(projYaml, projectDir))

        val field = ChipSearchField()
        field.setCatalog(listOf(ProbeChipTarget("STM32G071GB", "STM32G0")))
        field.setCustomTargets(entries[0].parsed.toChipTargets("Custom YAML"))
        field.text = ""
        assertEquals(listOf("MY_MCU_64K", "MY_MCU_128K", "STM32G071GB"), field.matches().map { it.name })
        field.text = "MY_MCU"
        assertEquals(setOf("MY_MCU_64K", "MY_MCU_128K"), field.matches().map { it.name }.toSet())
    }

    private fun writeMinimalElf(file: File, eMachine: Int, paddr: Int, vaddr: Int, size: Int): File {
        val headerSize = 52
        val phSize = 32
        val payloadOffset = headerSize + phSize
        val total = payloadOffset + size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        // ELF32 little-endian header
        buf.putInt(0, 0x464c457f)
        buf.put(4, 1) // ELFCLASS32
        buf.put(5, 1) // ELFDATA2LSB
        buf.put(6, 1) // EV_CURRENT
        buf.putShort(16, 2) // ET_EXEC
        buf.putShort(18, eMachine.toShort())
        buf.putInt(20, 1) // EV_CURRENT
        buf.putInt(28, headerSize) // e_phoff
        buf.putShort(40, headerSize.toShort())
        buf.putShort(42, phSize.toShort())
        buf.putShort(44, 1) // e_phnum
        // PT_LOAD program header
        buf.putInt(headerSize + 0, 1) // PT_LOAD
        buf.putInt(headerSize + 4, payloadOffset)
        buf.putInt(headerSize + 8, vaddr)
        buf.putInt(headerSize + 12, paddr)
        buf.putInt(headerSize + 16, size)
        buf.putInt(headerSize + 20, size)
        file.writeBytes(buf.array())
        return file
    }
}
