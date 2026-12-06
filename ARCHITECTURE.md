# probe-rs Visual Debugger for RustRover — Collaboration & Module Contract

This repository implements an IntelliJ Platform / RustRover visual debugger plugin powered by `probe-rs dap-server` and `probe-rs` CLI.

## Build & Test Command (Windows)
Use the local RustRover JBR 25 runtime:
```powershell
$env:JAVA_HOME = "D:\Jetbrains_programs\RustRover\jbr"
.\gradlew.bat test compileKotlin
```

## Strict Package Ownership (Conflict-Free Parallel Development)

1. **Shared Data Contract (`com.probers.debug.model`)** — *Frozen shared types (do not break existing signatures)*
   - `DebugModels.kt`: `ProbeRsLaunchSettings`, `EmbeddedCargoProject`, `ProbeInfo`, `RttChannelConfig`, `DefmtLogLevel`, `ParsedLogLine`, etc.
   - `SvdAndDiagModels.kt`: `SvdDevice`, `SvdPeripheral`, `SvdRegister`, `SvdField`, `SvdEnumeratedValue`, `CortexMFaultFlag`, `CortexMFaultReport`, etc.

2. **Codex Owned Packages (`com.probers.debug.svd` & `com.probers.debug.project`)**
   - `src/main/kotlin/com/probers/debug/svd/SvdParser.kt`:
     - Pure Kotlin XML parser (`javax.xml.parsers.DocumentBuilderFactory` with XXE disabled) returning `SvdDevice`.
     - Must support hex (`0x...`), binary (`#...` or `0b...`), and decimal numbers in SVD tags; `<peripheral derivedFrom="...">` inheritance; `<registers>` with `<cluster>` flattening (prefixing cluster name, adding cluster `addressOffset`) and simple `<dim>` array expansion (`%s`); `<fields>` supporting all 3 CMSIS-SVD bit range styles (`<bitOffset>`+`<bitWidth>`, `<lsb>`+`<msb>`, and `<bitRange>[msb:lsb]</bitRange>`); `<enumeratedValues>`; `<access>` and `<readAction>`.
     - Expose `object SvdParser { fun parse(xmlContent: String): SvdDevice; fun parse(file: java.io.File): SvdDevice }`.
   - `src/main/kotlin/com/probers/debug/svd/CortexMFaultAnalyzer.kt`:
     - Decodes ARMv7-M / ARMv8-M System Control Block fault status registers (`CFSR` = `MMFSR[7:0]` + `BFSR[15:8]` + `UFSR[31:16]`, `HFSR`, `MMFAR`, `BFAR`) into `CortexMFaultReport`.
     - Must check `MMARVALID` (bit 7 of CFSR) and `BFARVALID` (bit 15 of CFSR), decode all standard Cortex-M fault bits (`IACCVIOL`, `DACCVIOL`, `MUNSTKERR`, `MSTKERR`, `MLSPERR`, `IBUSERR`, `PRECISERR`, `IMPRECISERR`, `UNSTKERR`, `STKERR`, `LSPERR`, `UNDEFINSTR`, `INVSTATE`, `INVPC`, `NOCP`, `STKOF`, `UNALIGNED`, `DIVBYZERO`, `VECTTBL`, `FORCED`, `DEBUGEVT`) with clear Chinese titles & actionable explanations.
     - Expose `object CortexMFaultAnalyzer { fun analyze(cfsr: Long, hfsr: Long, mmfar: Long? = null, bfar: Long? = null): CortexMFaultReport }`.
   - `src/main/kotlin/com/probers/debug/project/CargoEmbeddedDetector.kt`:
     - Scans a workspace root directory (up to depth 3, skipping `target`, `.git`, `.gradle`, `.intellijPlatform`, `build`) for Rust embedded projects (`Cargo.toml` + `.cargo/config.toml` or `.cargo/config` or `Embed.toml`).
     - Extracts `--chip <CHIP>` from `runner = [...]` or `runner = "probe-rs run --chip ..."` in `.cargo/config.toml`, or `chip = "..."` in `Embed.toml`; extracts `[build] target = "..."`; extracts package name & `[[bin]]` names (defaulting to package name if `src/main.rs` exists); computes `defaultElfPath` (`target/<triple>/debug/<bin>`); detects `defmt` usage (`Cargo.toml` dependency or `-Tdefmt.x` or `DEFMT_LOG`); finds any `.svd` file in the project directory (`svdCandidatePath`).
     - Expose `object CargoEmbeddedDetector { fun detectProjects(workspaceRoot: java.nio.file.Path): List<EmbeddedCargoProject> }`.
   - `src/main/kotlin/com/probers/debug/project/DefmtLogParser.kt`:
     - Parses lines streamed from `probe-rs` RTT/`defmt` output into `ParsedLogLine`.
     - Handles standard `defmt` formats (e.g., `0.000123 INFO Hello world`, `[INFO] ...`, ANSI escape codes stripped cleanly, and location lines like `└─ app::main @ src/main.rs:42` or inline `(src/main.rs:42)`).
     - Expose `object DefmtLogParser { fun parseLine(rawLine: String): ParsedLogLine; fun stripAnsi(text: String): String }`.
   - Unit tests under `src/test/kotlin/com/probers/debug/svd/` and `src/test/kotlin/com/probers/debug/project/` (JUnit 4 `@Test`).

3. **Antigravity Owned Packages (`com.probers.debug.dap`, `cli`, `run`, `xdebug`, `ui`, and `plugin.xml`)**
   - `com.probers.debug.dap`: `DapTransport`, `ProbeRsDapClient` (`initialize`, `launch`, `attach`, breakpoints, threads/cores, stack frames, scopes/variables, `setVariable`, `evaluate`, `readMemory`, `writeMemory`, `disassemble`, `rttWindowOpened` handshake, `probe-rs-rtt-*` events).
   - `com.probers.debug.cli`: `ProbeRsCliService` (`listProbes`, `listChips`, `resetTarget`, `eraseTarget`, `downloadFirmware`).
   - `com.probers.debug.run`: `ProbeRsConfigurationType`, `ProbeRsRunConfiguration`, `ProbeRsSettingsEditor`, `ProbeRsProgramRunner` (with `cargo build` pre-launch execution).
   - `com.probers.debug.xdebug`: `ProbeRsDebugProcess` (`XDebugProcess`), breakpoint handlers (Line, Function, Watchpoint + hardware quota warning), `XExecutionStack`, `XStackFrame`, `XValue` (Dec/Hex/Bin + `XValueModifier`), `XDebuggerEvaluator`.
   - `com.probers.debug.ui`: `RttConsolePanel`, `PeripheralRegistersPanel`, `MemoryAndDiagPanel`, `ProbeRsToolWindowFactory`.
