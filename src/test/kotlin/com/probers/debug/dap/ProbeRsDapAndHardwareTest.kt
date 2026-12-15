package com.probers.debug.dap

import com.google.gson.JsonParser
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.DefmtLogLevel
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.model.RttChannelConfig
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.SvdPeripheral
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.DefmtLogParser
import com.probers.debug.run.ProbeRsRunConfiguration
import com.probers.debug.svd.CortexMFaultAnalyzer
import com.probers.debug.svd.SvdParser
import com.probers.debug.ui.BuiltInSvdPresets
import com.probers.debug.ui.PeripheralRegistersPanel
import com.probers.debug.xdebug.MultiRadixFormatter
import com.probers.debug.xdebug.PhysicalStepOut
import com.probers.debug.xdebug.StepOutPlan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ProbeRsDapAndHardwareTest {

    @Test
    fun `DapTransport handles UTF-8 multi-byte frames, events, and primitive responses`() {
        val clientToServerOut = PipedOutputStream()
        val clientToServerIn = PipedInputStream(clientToServerOut, 65536)
        val serverToClientOut = PipedOutputStream()
        val serverToClientIn = PipedInputStream(serverToClientOut, 65536)

        val receivedRtt = AtomicReference<DapRttDataEvent>()
        val rttAckLatch = CountDownLatch(1)

        val serverThread = Thread {
            fun writeServerFrame(json: String) {
                writeDapFrame(serverToClientOut, json)
            }

            val req1 = readDapFrame(clientToServerIn)
            assertNotNull(req1)
            writeServerFrame("""{"seq":1,"type":"event","event":"output","body":{"category":"console","output":"中文路径 E:\\probe-rs debug 测试\n"}}""")
            writeServerFrame("""{"seq":2,"type":"response","request_seq":1,"success":true,"command":"initialize","body":{"supportsReadMemoryRequest":true,"supportsSetVariable":true}}""")

            writeServerFrame("""{"seq":3,"type":"event","event":"probe-rs-rtt-channel-config","body":{"channelNumber":0,"channelName":"defmt","dataFormat":"Defmt"}}""")
            val ackText = readDapFrame(clientToServerIn) ?: ""
            if (ackText.contains("rttWindowOpened")) {
                rttAckLatch.countDown()
            }
            writeServerFrame("""{"seq":4,"type":"response","request_seq":2,"success":true,"command":"rttWindowOpened","body":{}}""")
            writeServerFrame("""{"seq":5,"type":"event","event":"probe-rs-rtt-data","body":{"channelNumber":0,"data":"[INFO ] 温度=26℃\n"}}""")

            val req3 = readDapFrame(clientToServerIn)
            assertNotNull(req3)
            writeServerFrame("""{"seq":6,"type":"response","request_seq":3,"success":true,"command":"pause","body":"Core stopped at address 0x08000400"}""")
        }.apply { isDaemon = true; start() }

        val rttDataLatch = CountDownLatch(1)
        val client = ProbeRsDapClient.overStreams(serverToClientIn, clientToServerOut)
        client.addListener(object : ProbeRsDapListener {
            override fun onRttData(event: DapRttDataEvent) {
                receivedRtt.set(event)
                rttDataLatch.countDown()
            }
        })

        val caps = client.initialize().get(5, TimeUnit.SECONDS)
        assertTrue(caps.supportsReadMemoryRequest)
        assertTrue(caps.supportsSetVariable)

        assertTrue("Client should auto-acknowledge RTT channel config", rttAckLatch.await(5, TimeUnit.SECONDS))
        assertTrue("Client should receive RTT UTF-8 data", rttDataLatch.await(5, TimeUnit.SECONDS))
        assertEquals("[INFO ] 温度=26℃\n", receivedRtt.get()?.data)

        val pauseBody = client.pause(0).get(5, TimeUnit.SECONDS)
        assertNotNull(pauseBody)

        client.close()
        serverThread.join(2000)
    }

    @Test
    fun `Full DAP debug session lifecycle exercises breakpoints, stack, variables, memory, disassemble, and disconnect`() {
        val clientToServerOut = PipedOutputStream()
        val clientToServerIn = PipedInputStream(clientToServerOut, 65536)
        val serverToClientOut = PipedOutputStream()
        val serverToClientIn = PipedInputStream(serverToClientOut, 65536)

        val serverThread = Thread {
            var serverSeq = 1
            while (true) {
                val raw = readDapFrame(clientToServerIn) ?: break
                val req = JsonParser.parseString(raw).asJsonObject
                val reqSeq = req.get("seq").asInt
                when (val cmd = req.get("command").asString) {
                    "initialize" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"initialize","body":{"supportsConfigurationDoneRequest":true,"supportsReadMemoryRequest":true,"supportsWriteMemoryRequest":true,"supportsDisassembleRequest":true,"supportsSetVariable":true}}"""
                        )
                    }
                    "launch" -> {
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"launch","body":{}}""")
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"event","event":"initialized","body":{}}""")
                    }
                    "setBreakpoints" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"setBreakpoints","body":{"breakpoints":[{"id":1,"verified":true,"line":23}]}}"""
                        )
                    }
                    "configurationDone" -> {
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"configurationDone","body":{}}""")
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"event","event":"stopped","body":{"reason":"breakpoint","threadId":0,"allThreadsStopped":true}}""")
                    }
                    "threads" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"threads","body":{"threads":[{"id":0,"name":"0-STM32F439ZI"}]}}"""
                        )
                    }
                    "stackTrace" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"stackTrace","body":{"stackFrames":[{"id":10,"name":"next_count","line":23,"column":5,"instructionPointerReference":"0x08000510","source":{"name":"main.rs","path":"E:\\probe-rs debug\\test1\\src\\main.rs"}}]}}"""
                        )
                    }
                    "scopes" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"scopes","body":{"scopes":[{"name":"Locals","presentationHint":"locals","variablesReference":100},{"name":"Registers","presentationHint":"registers","variablesReference":200}]}}"""
                        )
                    }
                    "variables" -> {
                        val ref = req.getAsJsonObject("arguments").get("variablesReference").asInt
                        val varsJson = if (ref == 100) {
                            """[{"name":"count","value":"42","type":"u32","variablesReference":0}]"""
                        } else {
                            """[{"name":"R0","value":"0x0000002a","type":"Platform Register","variablesReference":0}]"""
                        }
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"variables","body":{"variables":$varsJson}}""")
                    }
                    "setVariable" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"setVariable","body":{"value":"99","type":"u32","variablesReference":0}}"""
                        )
                    }
                    "evaluate" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"evaluate","body":{"result":"43","type":"u32","variablesReference":0}}"""
                        )
                    }
                    "readMemory" -> {
                        val b64 = Base64.getEncoder().encodeToString(byteArrayOf(0x00, 0x02, 0x00, 0x00)) //PRECISERR in CFSR bit 9
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"readMemory","body":{"address":"0xE000ED28","data":"$b64"}}"""
                        )
                    }
                    "writeMemory" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"writeMemory","body":{"bytesWritten":4}}"""
                        )
                    }
                    "disassemble" -> {
                        writeDapFrame(
                            serverToClientOut,
                            """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"disassemble","body":{"instructions":[{"address":"0x08000510","instructionBytes":"01 30","instruction":"adds r0, #1"}]}}"""
                        )
                    }
                    "disconnect" -> {
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"disconnect","body":{}}""")
                        break
                    }
                    else -> {
                        writeDapFrame(serverToClientOut, """{"seq":${serverSeq++},"type":"response","request_seq":$reqSeq,"success":true,"command":"$cmd","body":{}}""")
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val initLatch = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val client = ProbeRsDapClient.overStreams(serverToClientIn, clientToServerOut)
        client.addListener(object : ProbeRsDapListener {
            override fun onInitialized() = initLatch.countDown()
            override fun onStopped(event: DapStoppedEvent) = stopLatch.countDown()
        })

        client.initialize().get(5, TimeUnit.SECONDS)
        client.launchOrAttach(ProbeRsLaunchSettings(chip = "STM32F439ZI", programBinary = "E:/probe-rs debug/test1/target/thumbv7em-none-eabihf/debug/test1")).get(5, TimeUnit.SECONDS)
        assertTrue(initLatch.await(5, TimeUnit.SECONDS))

        val bps = client.setBreakpoints("e:/probe-rs debug/test1/src/main.rs", listOf(DapSourceBreakpoint(23))).get(5, TimeUnit.SECONDS)
        assertTrue(bps.single().verified)

        client.configurationDone().get(5, TimeUnit.SECONDS)
        assertTrue(stopLatch.await(5, TimeUnit.SECONDS))

        val threads = client.threads().get(5, TimeUnit.SECONDS)
        assertEquals("0-STM32F439ZI", threads.single().name)

        val frames = client.stackTrace(0).get(5, TimeUnit.SECONDS)
        assertEquals("next_count", frames.single().name)

        val scopes = client.scopes(frames.single().id).get(5, TimeUnit.SECONDS)
        assertEquals(2, scopes.size)

        val locals = client.variables(100).get(5, TimeUnit.SECONDS)
        assertEquals("42", locals.single().value)
        assertEquals("42  [0x2A | 0b00101010]", MultiRadixFormatter.enrichNumericDisplay("42", "u32"))

        val updatedVar = client.setVariable(100, "count", "99").get(5, TimeUnit.SECONDS)
        assertEquals("99", updatedVar.value)

        val evalRes = client.evaluate("count + 1", 10).get(5, TimeUnit.SECONDS)
        assertEquals("43", evalRes.result)

        val mem = client.readMemory("0xE000ED28", 4).get(5, TimeUnit.SECONDS)
        assertArrayEquals(byteArrayOf(0x00, 0x02, 0x00, 0x00), mem.data)
        val cfsr = PeripheralRegistersPanel.decodeLittleEndian(mem.data)
        val fault = CortexMFaultAnalyzer.analyze(cfsr, 0x4000_0000L)
        assertTrue(fault.activeFlags.any { it.bitName == "PRECISERR" })
        assertTrue(fault.activeFlags.any { it.bitName == "FORCED" })

        val written = client.writeMemory("0x40020414", PeripheralRegistersPanel.encodeLittleEndian(0x80L, 4)).get(5, TimeUnit.SECONDS)
        assertEquals(4, written)

        val insns = client.disassemble("0x08000510", 4, 0).get(5, TimeUnit.SECONDS)
        assertEquals("adds r0, #1", insns.single().instruction)

        client.close()
        serverThread.join(2000)
    }

    @Test
    fun `ProbeRsCliService parses ST-Link and CMSIS-DAP probe list lines`() {
        val sample = """
            The following debug probes were found:
            [0]: STLink V2-1 -- 0483:374b:066DFF485756785187072928 (ST-LINK)
            [1]: CMSIS-DAP v2 -- 0d28:0204 (CMSIS-DAP)
        """.trimIndent()
        val probes = ProbeRsCliService.parseProbeListOutput(sample)
        assertEquals(2, probes.size)
        assertEquals("STLink V2-1", probes[0].identifier)
        assertEquals("0483:374b:066DFF485756785187072928", probes[0].probeSelector)
        assertEquals("0d28:0204", probes[1].probeSelector)
    }

    @Test
    fun `BuiltInSvdPresets parses cleanly with derivedFrom peripherals and Nucleo LED bitfields`() {
        val device = SvdParser.parse(BuiltInSvdPresets.STM32F4_CORTEX_M4_SVD)
        assertEquals("STM32F4xx_CortexM4_Preset", device.name)
        val gpiob = device.peripherals.firstOrNull { it.name == "GPIOB" }
        assertNotNull(gpiob)
        assertEquals(0x40020400L, gpiob!!.baseAddress)

        val odr = gpiob.registers.firstOrNull { it.name == "ODR" }
        assertNotNull(odr)
        val ld2Field = odr!!.fields.firstOrNull { it.name == "ODR7_LD2_BLUE" }
        assertNotNull(ld2Field)
        assertEquals(7, ld2Field!!.bitOffset)
        assertEquals(0x80L, ld2Field.apply(0L, 1L))

        val gpioa = device.peripherals.firstOrNull { it.name == "GPIOA" }
        assertNotNull(gpioa)
        assertEquals(0x40020000L, gpioa!!.baseAddress)
        assertTrue(gpioa.registers.any { it.name == "ODR" })

        val coreOnly = SvdParser.parse(BuiltInSvdPresets.CORTEX_M_CORE_ONLY_SVD)
        assertEquals(3, coreOnly.peripherals.size)
        assertFalse(coreOnly.peripherals.any { it.name.startsWith("GPIO") })
    }

    @Test
    fun `Review regression checks - Attach safety, verifyAfterFlashing, RTT REPL write, and unsigned 64-bit hex`() {
        // 1. P0: Attach mode or flashingEnabled=false must NEVER emit `probe-rs run`
        val attachArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(
            ProbeRsLaunchSettings(mode = DebugSessionMode.ATTACH, chip = "STM32F439ZI", programBinary = "fw.elf")
        )
        assertEquals("attach", attachArgs[1])
        assertFalse(attachArgs.contains("run"))

        val noFlashLaunchArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(
            ProbeRsLaunchSettings(mode = DebugSessionMode.LAUNCH, flashingEnabled = false, chip = "STM32F439ZI",
                programBinary = "fw.elf", connectUnderReset = true, allowEraseAll = true, catchReset = true,
                catchHardfault = true, verifyAfterFlashing = true, flashEraseMode = FlashEraseMode.FULL_CHIP_ERASE)
        )
        assertEquals("attach", noFlashLaunchArgs[1])
        assertTrue(noFlashLaunchArgs.none { it in setOf("--connect-under-reset", "--allow-erase-all",
            "--catch-reset", "--catch-hardfault", "--verify", "--chip-erase") })

        val normalRunArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(
            ProbeRsLaunchSettings(mode = DebugSessionMode.LAUNCH, flashingEnabled = true, verifyAfterFlashing = true, chip = "STM32F439ZI", programBinary = "fw.elf")
        )
        assertEquals("run", normalRunArgs[1])
        assertTrue(normalRunArgs.contains("--verify"))

        // 2. P1: DAP launch payload uses `verifyAfterFlashing` (probe-rs 0.32 schema) and omits flashingConfig on ATTACH
        val c2sOut = PipedOutputStream()
        val c2sIn = PipedInputStream(c2sOut, 16384)
        val s2cOut = PipedOutputStream()
        val s2cIn = PipedInputStream(s2cOut, 16384)
        val client = ProbeRsDapClient.overStreams(s2cIn, c2sOut)
        try {
            val launchJson = client.buildLaunchPayload(
                ProbeRsLaunchSettings(mode = DebugSessionMode.LAUNCH, chip = "STM32F439ZI", verifyAfterFlashing = true)
            )
            val fc = launchJson.getAsJsonObject("flashingConfig")
            val formats = launchJson.getAsJsonArray("coreConfigs")[0].asJsonObject.getAsJsonArray("rttChannelFormats")
            assertTrue(formats[0].asJsonObject["showLocation"].asBoolean)
            assertTrue(formats[0].asJsonObject["logFormat"].asString.contains("{F}:{l}"))
            assertTrue(fc.get("verifyAfterFlashing").asBoolean)
            assertFalse(fc.has("verify"))

            val attachSettings = ProbeRsLaunchSettings(
                mode = DebugSessionMode.ATTACH,
                chip = "STM32F439ZI",
                connectUnderReset = true,
                allowEraseAll = true,
                catchReset = true
            )
            assertEquals("attach", ProbeRsDapClient.launchCommand(attachSettings))
            val attachJson = client.buildLaunchPayload(attachSettings)
            assertFalse(attachJson.has("flashingConfig"))
            assertFalse(attachJson.has("allowEraseAll"))
            assertFalse(attachJson.get("connectUnderReset").asBoolean)
            assertFalse(attachJson.getAsJsonArray("coreConfigs")[0].asJsonObject.get("catchReset").asBoolean)

            // LAUNCH with flashingEnabled=false still sends DAP `launch` with flashingEnabled=false so the MCU
            // resets cleanly from entry (hitting #[cortex_m_rt::entry] breakpoints) without touching Flash.
            val noFlash = ProbeRsLaunchSettings(
                mode = DebugSessionMode.LAUNCH,
                chip = "STM32F439ZI",
                flashingEnabled = false,
                flashEraseMode = FlashEraseMode.FULL_CHIP_ERASE,
                preverifyBeforeFlashing = true,
                verifyAfterFlashing = true,
                connectUnderReset = true,
                allowEraseAll = true,
                haltAfterReset = true,
                catchReset = true
            )
            assertEquals("launch", ProbeRsDapClient.launchCommand(noFlash))
            assertEquals("launch", ProbeRsDapClient.launchCommand(noFlash.copy(flashingEnabled = true)))
            val noFlashJson = client.buildLaunchPayload(noFlash)
            val noFlashFc = noFlashJson.getAsJsonObject("flashingConfig")
            assertNotNull(noFlashFc)
            assertFalse(noFlashFc.get("flashingEnabled").asBoolean)
            assertTrue(noFlashFc.get("haltAfterReset").asBoolean)
            assertFalse(noFlashFc.has("fullChipErase"))
            assertFalse(noFlashFc.has("verifyBeforeFlashing"))
            assertFalse(noFlashFc.has("verifyAfterFlashing"))
            assertFalse(noFlashJson.has("allowEraseAll"))
            assertTrue(noFlashJson.get("connectUnderReset").asBoolean)
            assertTrue(noFlashJson.getAsJsonArray("coreConfigs")[0].asJsonObject.get("catchReset").asBoolean)

            // 3. P1: RTT down-channel uses REPL evaluate `rtt write <ch> <msg>` without double newline
            val capturedEval = AtomicReference<String>()
            val server = Thread {
                val frame = readDapFrame(c2sIn) ?: return@Thread
                capturedEval.set(frame)
                val req = JsonParser.parseString(frame).asJsonObject
                writeDapFrame(
                    s2cOut,
                    """{"seq":1,"type":"response","request_seq":${req.get("seq").asInt},"success":true,"command":"evaluate","body":{"result":"ok","variablesReference":0}}"""
                )
            }.apply { isDaemon = true; start() }

            val rttRes = client.sendRttDownData(0, "led on\n").get(5, TimeUnit.SECONDS)
            assertEquals("ok", rttRes.result)
            val sentObj = JsonParser.parseString(capturedEval.get()).asJsonObject.getAsJsonObject("arguments")
            assertEquals("repl", sentObj.get("context").asString)
            assertEquals("rtt write 0 led on", sentObj.get("expression").asString)
            server.join(1000)
        } finally {
            client.close()
        }

        // 4. P2: High-bit 64-bit address formats as unsigned hex without minus sign
        val highAddr = (1UL shl 63).toLong()
        assertEquals("0x8000000000000000", PeripheralRegistersPanel.formatHexAddress(highAddr, padDigits = 16))
    }

    @Test
    fun test1CortexMHardwareSession() = exerciseFirmware("test1")

    @Test
    fun test1MeanStepOutHardwareSession() {
        val selector = System.getenv("PROBE_RS_HW_PROBE").orEmpty()
        assumeTrue("Select the Nucleo to run the physical Step Out regression", selector.isNotBlank())
        val project = CargoEmbeddedDetector.detectProjects(Paths.get("").toAbsolutePath()).single { it.name == "test1" }
        val source = File(project.projectDir, "src/dsp.rs")
        val settings = ProbeRsLaunchSettings(chip = requireNotNull(project.chip), probeSelector = selector,
            workingDirectory = project.projectDir, programBinary = requireNotNull(project.defaultElfPath),
            cargoTargetTriple = requireNotNull(project.targetTriple), haltAfterReset = false, rttEnabled = false)
        val ready = CountDownLatch(1)
        val stops = LinkedBlockingQueue<DapStoppedEvent>()
        ProbeRsDapClient.spawnProcess(settings).use { client ->
            client.addListener(object : ProbeRsDapListener {
                override fun onInitialized() = ready.countDown()
                override fun onStopped(event: DapStoppedEvent) { stops.add(event) }
            })
            fun framesAfterStop(): Pair<DapStoppedEvent, List<DapStackFrame>> {
                val event = requireNotNull(stops.poll(10, TimeUnit.SECONDS)) { "No hardware stop" }
                val frames = client.stackTracePage(requireNotNull(event.threadId), 0, 50).get(10, TimeUnit.SECONDS).stackFrames
                println("stop=$event stack=" + frames.joinToString("\n") { "${it.name} ${it.instructionPointerReference} ${it.source?.path}:${it.line}" })
                return event to frames
            }
            val caps = client.initialize().get(10, TimeUnit.SECONDS)
            println("Step Out capabilities=$caps")
            client.launchOrAttach(settings).get(120, TimeUnit.SECONDS)
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            val entry = client.setBreakpoints(source.path, listOf(DapSourceBreakpoint(41))).get(10, TimeUnit.SECONDS).single()
            assertTrue("Entry breakpoint: $entry", entry.verified)
            stops.clear()
            client.configurationDone().get(10, TimeUnit.SECONDS)
            val (hit, frames) = framesAfterStop()
            assertTrue(frames.first().name.contains("mean_q8"))
            val tid = requireNotNull(hit.threadId)
            val userBp = client.setBreakpoints(source.path, listOf(DapSourceBreakpoint(23))).get(10, TimeUnit.SECONDS).single()
            assertTrue("Caller breakpoint: $userBp", userBp.verified)
            println("entry=$entry user=$userBp triple=${settings.cargoTargetTriple}")
            val expectedReturn = requireNotNull(StepOutPlan.codeAddress(frames[1].instructionPointerReference)) + 2
            val userAddress = requireNotNull(StepOutPlan.codeAddress(userBp.instructionReference))
            val error = AtomicReference<Throwable?>()
            val stepping = PhysicalStepOut(client, project.projectDir, settings.cargoTargetTriple,
                hasBreakpointAt = { it == userAddress },
                mayBeUserStop = { StepOutPlan.codeAddress(it.instructionPointerReference) == userAddress },
                restoreUnknownSourceBreakpoints = {}, onFailure = { _, ex -> error.set(ex) })
            try {
                stepping.start(tid, frames)
                var stopped = framesAfterStop()
                while (stepping.stopped(stopped.first, stopped.second)) stopped = framesAfterStop()
                assertEquals(null, error.get())
                val returned = stopped.second.first()
                assertTrue("Step Out should return to Filter::update: $returned", returned.name.contains("Filter::update"))
                assertEquals("Must stop at this activation's return instruction", expectedReturn,
                    StepOutPlan.codeAddress(returned.instructionPointerReference))
                assertEquals("Unexpected user frame behind caller", frames[2].name, stopped.second[1].name)
                client.continueExecution(tid).get(10, TimeUnit.SECONDS)
                val (nextStop, nextStack) = framesAfterStop()
                assertEquals("breakpoint", nextStop.reason)
                assertEquals("Original user breakpoint must survive Step Out", userAddress,
                    StepOutPlan.codeAddress(nextStack.first().instructionPointerReference))
            } finally {
                stepping.cancel()
            }
        }
    }

    @Test
    fun test2EmbassyHardwareSession() = exerciseFirmware("test2")

    private fun exerciseFirmware(name: String) {
        // These tests replace the firmware on the selected board. An ordinary test run leaves USB alone.
        val selector = System.getenv("PROBE_RS_HW_PROBE").orEmpty()
        assumeTrue("Set PROBE_RS_HW_PROBE to the Nucleo probe selector to flash the two test images", selector.isNotBlank())
        val project = CargoEmbeddedDetector.detectProjects(Paths.get("").toAbsolutePath()).single { it.name == name }
        assertEquals("STM32F439ZI", project.chip)
        assertTrue(project.usesDefmt)
        val elf = File(requireNotNull(project.defaultElfPath))
        assertTrue("Build $name before running its hardware test: $elf", elf.isFile)
        val source = File(project.projectDir, "src/main.rs")
        // Rust maps wrapping_add to core's inline definition. The epilogue maps back to main.rs
        // after the argument has been saved, so both a source breakpoint and the DWARF local resolve.
        val lines = source.readLines()
        val start = lines.indexOfFirst { it.startsWith("fn next_count(") }
        require(start >= 0) { "Missing next_count in $source" }
        val line = (start + 1 until lines.size).first { lines[it].trim() == "}" } + 1
        val settings = ProbeRsLaunchSettings(
            chip = requireNotNull(project.chip),
            probeSelector = selector,
            workingDirectory = project.projectDir,
            programBinary = elf.absolutePath,
            flashingEnabled = true,
            verifyAfterFlashing = true,
            haltAfterReset = false,
            rttEnabled = true,
            rttChannels = listOf(RttChannelConfig(0, "defmt", RttDataFormat.DEFMT, true))
        )
        val device = SvdParser.parse(BuiltInSvdPresets.STM32F4_CORTEX_M4_SVD)
        val initialized = CountDownLatch(1)
        val stops = LinkedBlockingQueue<DapStoppedEvent>()
        val logs = LinkedBlockingQueue<String>()
        val diagnosticTail = StringBuffer()
        fun printAdapterFailure(stage: String, error: Throwable) {
            println("$name $stage: ${error.message}\nLast adapter output:\n$diagnosticTail")
        }
        ProbeRsDapClient.spawnProcess(settings).use { client ->
            client.addListener(object : ProbeRsDapListener {
                private var partialLine = ""
                override fun onInitialized() = initialized.countDown()
                override fun onStopped(event: DapStoppedEvent) { stops.add(event) }
                override fun onRttData(event: DapRttDataEvent) {
                    if (event.channelNumber != 0) return
                    val lines = (partialLine + event.data).split('\n')
                    partialLine = lines.last()
                    for (entry in lines.dropLast(1)) {
                        if (entry.contains("$name count=")) logs.add(entry)
                    }
                }
                override fun onShowMessage(severity: String, message: String) {
                    if (severity.equals("error", ignoreCase = true)) println("$name DAP error: $message")
                }
                override fun onOutput(category: String, output: String) {
                    synchronized(diagnosticTail) {
                        diagnosticTail.append("[$category] ").append(output)
                        if (diagnosticTail.length > 8192) diagnosticTail.delete(0, diagnosticTail.length - 8192)
                    }
                }
                override fun onTransportClosed(error: Throwable?) {
                    if (error != null) printAdapterFailure("DAP transport closed", error)
                }
            })
            client.initialize().get(10, TimeUnit.SECONDS)
            try {
                client.launchOrAttach(settings).get(120, TimeUnit.SECONDS)
            } catch (error: Exception) {
                printAdapterFailure("DAP launch failed", error)
                throw error
            }
            assertTrue("DAP never initialized for $name", initialized.await(10, TimeUnit.SECONDS))
            val bp = client.setBreakpoints(source.path, listOf(DapSourceBreakpoint(line))).get(10, TimeUnit.SECONDS).single()
            assertTrue("Unverified $source:$line: ${bp.message}", bp.verified)
            stops.clear() // Discard pre-configuration reset/halt notifications.
            client.configurationDone().get(10, TimeUnit.SECONDS)

            fun awaitBreakpoint(): Int {
                val stop = requireNotNull(stops.poll(15, TimeUnit.SECONDS)) { "$name never hit $source:$line" }
                assertTrue("Unexpected stop: $stop", stop.reason.equals("breakpoint", ignoreCase = true))
                return requireNotNull(stop.threadId)
            }

            val tid = awaitBreakpoint()
            assertTrue(client.threads().get(5, TimeUnit.SECONDS).any { it.id == tid })
            val first = client.stackTracePage(tid, 0, 1).get(5, TimeUnit.SECONDS)
            val second = client.stackTracePage(tid, 1, 1).get(5, TimeUnit.SECONDS)
            val top = first.stackFrames.first()
            val caller = second.stackFrames.first()
            assertTrue("Expected distinct stack frames on two pages", top.id != caller.id)
            assertTrue("Expected next_count at ${bp.line}, got $top", top.name.contains("next_count"))
            val pc = requireNotNull(top.instructionPointerReference)
            val pcValue = requireNotNull(PeripheralRegistersPanel.parseNumericLiteral(pc))
            assertTrue("Expected breakpoint in STM32 internal flash: $pc", pcValue in 0x08000000L..0x081FFFFFL)
            val scopes = client.scopes(top.id).get(5, TimeUnit.SECONDS)
            val locals = scopes.single { it.presentationHint == "locals" }
            val count = client.variables(locals.variablesReference).get(5, TimeUnit.SECONDS).single { it.name == "count" }
            assertNotNull("Unresolved local count: ${count.value}", PeripheralRegistersPanel.parseNumericLiteral(count.value))
            val regScope = scopes.single { it.name.equals("Registers", ignoreCase = true) }
            val registers = client.variables(regScope.variablesReference).get(5, TimeUnit.SECONDS)
            assertTrue("Missing core register values: $registers", registers.any { it.value.isNotBlank() && it.name.startsWith("R0", true) })
            val insns = client.disassemble(pc, 4, 0).get(5, TimeUnit.SECONDS)
            assertTrue("Missing Thumb instruction at $pc", insns.any {
                PeripheralRegistersPanel.parseNumericLiteral(it.address) == pcValue && !it.instructionBytes.isNullOrBlank()
            })
            val code = client.readMemory(pc, 4).get(5, TimeUnit.SECONDS)
            assertEquals(4, code.data.size)
            println("$name verified line=${bp.line} pc=$pc frame=${top.name} caller=${caller.name} count=${count.value} " +
                "registers=${registers.take(4).joinToString { "${it.name}=${it.value}" }} instruction=${insns.first().instruction}")
            if (name == "test1") {
                val sram = client.readMemory("0x20000000", 16).get(5, TimeUnit.SECONDS)
                assertEquals(0x20000000L, PeripheralRegistersPanel.parseNumericLiteral(sram.address))
                assertEquals(0, sram.unreadableBytes)
                assertEquals(16, sram.data.size)
                println("$name SRAM[0x20000000..0x2000000f]=${sram.data.joinToString(" ") { "%02X".format(it.toInt() and 0xff) }}")
            } else {
                val frames = (first.stackFrames + second.stackFrames).distinctBy { it.id }
                val asyncFrames = frames.filter { it.name.contains("async", ignoreCase = true) }
                assertTrue("Expected an async caller in ${frames.map { it.name }}", asyncFrames.isNotEmpty())
                println("$name async stack=${frames.joinToString(" <- ") { it.name }}")
            }

            val scb = device.peripherals.single { it.name == "SCB" }
            fun readRegister(peripheral: SvdPeripheral, registerName: String): Long {
                val register = peripheral.registers.single { it.name == registerName }
                val address = peripheral.absoluteAddress(register)
                val read = client.readMemory("0x${address.toString(16)}", register.byteSize).get(5, TimeUnit.SECONDS)
                assertEquals("$registerName short read", register.byteSize, read.data.size)
                return PeripheralRegistersPanel.decodeLittleEndian(read.data)
            }
            val faults = CortexMFaultAnalyzer.analyze(
                readRegister(scb, "CFSR"), readRegister(scb, "HFSR"), readRegister(scb, "MMFAR"), readRegister(scb, "BFAR")
            )
            println("$name CFSR=0x${faults.cfsr.toString(16)} HFSR=0x${faults.hfsr.toString(16)} ${faults.summary}")
            assertTrue("Unexpected fault: ${faults.summary}", faults.activeFlags.isEmpty())

            if (name == "test2") {
                val gpiob = device.peripherals.single { it.name == "GPIOB" }
                val pb7 = gpiob.registers.single { it.name == "ODR" }.fields.single { it.name == "ODR7_LD2_BLUE" }
                val before = pb7.extract(readRegister(gpiob, "ODR"))
                client.continueExecution(tid).get(5, TimeUnit.SECONDS)
                assertEquals(tid, awaitBreakpoint())
                val after = pb7.extract(readRegister(gpiob, "ODR"))
                println("$name GPIOB.ODR[7] at consecutive next_count stops: $before -> $after")
                assertEquals("PB7 should toggle once between iterations", before xor 1L, after)

                fun exerciseField(registerName: String, fieldName: String, expectedAddress: Long,
                                  expectedField: Long, temporaryField: Long) {
                    val register = gpiob.registers.single { it.name == registerName }
                    val field = register.fields.single { it.name == fieldName }
                    val address = gpiob.absoluteAddress(register)
                    assertEquals(expectedAddress, address)
                    assertEquals(4, register.byteSize)
                    val original = readRegister(gpiob, registerName)
                    assertEquals("$fieldName before edit", expectedField, field.extract(original))
                    fun write(value: Long) {
                        val bytes = PeripheralRegistersPanel.encodeLittleEndian(value, register.byteSize)
                        assertEquals(bytes.size, client.writeMemory("0x${address.toString(16)}", bytes).get(5, TimeUnit.SECONDS))
                    }
                    val edited = field.apply(original, temporaryField)
                    try {
                        write(edited)
                        assertEquals("$fieldName readback", edited, readRegister(gpiob, registerName))
                    } finally {
                        // The CPU stays halted throughout both the reversible write and the readback.
                        write(original)
                        assertEquals("$fieldName restoration", original, readRegister(gpiob, registerName))
                    }
                    println("$name GPIOB.$registerName @0x${address.toString(16)} $fieldName readback: " +
                        "$expectedField -> $temporaryField -> $expectedField (restored)")
                }
                exerciseField("MODER", "MODER7", 0x40020400L, 1, 0)
                exerciseField("ODR", pb7.name, 0x40020414L, after, after xor 1L)
            }
            client.setBreakpoints(source.path, emptyList()).get(5, TimeUnit.SECONDS)
            if (name == "test2") {
                client.stepIn(tid, instructionGranularity = true).get(5, TimeUnit.SECONDS)
                val step = requireNotNull(stops.poll(10, TimeUnit.SECONDS)) { "No stopped event after instruction step" }
                assertTrue("Expected a single-step stop, got $step", step.reason.equals("step", ignoreCase = true))
                assertEquals(tid, step.threadId)
                val steppedFrame = client.stackTracePage(tid, 0, 1).get(5, TimeUnit.SECONDS).stackFrames.first()
                val steppedPc = requireNotNull(steppedFrame.instructionPointerReference)
                val steppedAddress = requireNotNull(PeripheralRegistersPanel.parseNumericLiteral(steppedPc))
                assertTrue("Instruction step left PC unchanged at $pc", steppedAddress != pcValue)
                println("$name instruction step: $pc -> $steppedPc reason=${step.reason}")
            }
            client.continueExecution(tid).get(5, TimeUnit.SECONDS)
            val messagePattern = if (name == "test2") Regex("""test2 count=(\d+), led=(true|false)""")
                                 else Regex("""test1 count=(\d+)""")
            val samples = List(2) {
                val raw = requireNotNull(logs.poll(15, TimeUnit.SECONDS)) { "Timed out waiting for $name defmt RTT output" }
                val parsed = DefmtLogParser.parseLine(raw)
                println("$name RTT: ${parsed.level} ${parsed.message} @ ${parsed.sourceFile}:${parsed.sourceLine}")
                assertEquals(DefmtLogLevel.INFO, parsed.level)
                val located = com.probers.debug.ui.resolveRttSource(requireNotNull(parsed.sourceFile) { raw }, project.projectDir, null)
                val expected = File(project.projectDir, if (name == "test2") "src/tasks/leds.rs" else "src/main.rs")
                assertEquals(expected.canonicalFile, located?.canonicalFile)
                val location = requireNotNull(parsed.sourceLine)
                assertTrue(expected.readLines()[location - 1].contains("defmt::info!"))
                requireNotNull(messagePattern.find(parsed.message)) { "Unexpected RTT message: ${parsed.message}" }.groupValues
            }
            assertEquals(samples[0][1].toUInt() + 1u, samples[1][1].toUInt())
            if (name == "test2") assertTrue("LED log did not alternate", samples[0][2] != samples[1][2])
        }
    }

    private fun writeDapFrame(out: OutputStream, json: String) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val hdr = "Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        out.write(hdr)
        out.write(bytes)
        out.flush()
    }

    private fun readDapFrame(input: InputStream): String? {
        var len = -1
        while (true) {
            val lineBuf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) break
                if (b != '\r'.code) lineBuf.write(b)
            }
            val line = lineBuf.toString(StandardCharsets.US_ASCII.name())
            if (line.isEmpty()) {
                if (len >= 0) break
                continue
            }
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                len = line.substringAfter(':').trim().toInt()
            }
        }
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(body, off, len - off)
            if (r < 0) return null
            off += r
        }
        return String(body, StandardCharsets.UTF_8)
    }
}
