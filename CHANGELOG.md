<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# ChipProbe Debugger Changelog

## [0.5.2] - 2026-12-28

### Changed

- **Just My Code Default Stepping (Step Over & Step Into):** Both **Step Over (F8)** and **Step Into (F7)** now skip Rust stdlib (`core`/`std`) and third-party dependency crates by default so stepping stays focused on your project code and shows call results directly. Replaced the Settings checkbox with an opt-in **Allow stepping into third-party crates and Rust stdlib** option (unchecked by default, backward-compatible with existing `chipprobe-stepping.xml` persistence), while preserving **Force Step Into (`Alt+Shift+F7`)**, explicit library breakpoints, HardFault/Panic inspection, and paused **Frames** navigation into library source.

### Fixed

- **Prevent F7 Overshoot Across Subsequent User Calls on `probe-rs 0.32`:** After escaping a skipped library/stdlib callee back to the user's call-site line, inspect disassembled instructions remaining on the same source line before continuing — re-issuing `stepIn` only when a nested call remains on that line (e.g., `user_fn(dep().inner())`), and issuing `next` otherwise to avoid `probe-rs 0.32`'s inclusive `pc..=target_pc` single-step overshoot across the next line's user call.
- **Cargo 1.101 `trim-paths` External Path Classification:** Extended `RustStackPolicy` to recognize Cargo `trim-paths = "object"` remapped external prefixes (`/cargo/registry/src/`, `/cargo/git/checkouts/`, `/cargo/build-dir/`, `index.crates.io-<hash>/`).
- **English Run Configuration Ampersand Labels & Layout Test Isolation:** Wrapped `FormBuilder` labels in `ProbeRsSettingsEditor` with `JBLabel` so `Session & wire` and `Reset & exceptions` render literal `&` instead of Swing mnemonic underscores, and migrated `ProbeRsSettingsLayoutTest` to `BasePlatformTestCase` to remove test-order dependency.

## [0.5.1] - 2026-12-24

### Fixed

- **Dormant Mode on Non-Embedded Projects:** Added a unified lazy project activation gate (`ChipProbeProjectActivation`) backed by subprocess-free TOML inspection (`CargoEmbeddedDetector.hasEmbeddedProjectFast`). Plain host Rust crates and non-MCU cross-compile projects (such as Linux ARM64 or WebAssembly) stay completely untouched on startup — no `cargo metadata` subprocesses, no terminal listeners, no `.env` injection into official Cargo runs, and no `.idea/chipprobe/` directory creation — until the user explicitly invokes a ChipProbe action.
- **Misclick-Safe Sidebar & Lazy `.idea/chipprobe/` Creation:** Merely opening or clicking the ChipProbe sidebar icon no longer activates the plugin or runs an automatic USB probe scan on non-embedded projects; activation waits until the user triggers a concrete toolbar or context-menu action, adds a ChipProbe configuration, or saves ChipProbe environment settings. Even on embedded projects, `.idea/chipprobe/` is created only when effective environment variables are non-empty, an existing script needs clearing, or the user explicitly opens the terminal environment guide.
- **Cross-Platform Flash Manifest Paths & Table Header:** Normalized Windows-style backslash relative paths in `chipprobe-flash.toml` manifests on POSIX platforms and populated the manifest enabled-column header (`On` / `启用`) across both English and Simplified Chinese bundles.

## [0.5.0] - 2026-12-24

### Added

- **Custom Target Hub for Non-Built-In MCUs:** Manage saved project (`.idea/chipprobe/targets`) and global custom `probe-rs` target YAML collections, import ARM CMSIS-Pack (`.pack`) archives via `target-gen pack`, synthesize complete `ChipFamily` YAMLs from standalone Keil/CMSIS `.FLM` flash algorithms via `target-gen elf`, and pin custom YAML chip variants at the top of the chip search dropdown.
- **Custom Binary (`.bin`) & Declarative TOML Manifest Flashing:** Added the **Flash image** tab to the Flash Manager dialog and a direct **Flash Custom Image (`.bin` / TOML)…** action in Hardware Tools supporting single `.bin` / `.hex` / `.elf` / `.uf2` images (`--base-address`, `--skip`) as well as ordered multi-image `chipprobe-flash.toml` manifests with relative-path-first resolution, starter template generation, per-row toggles, `max_size` / `end_address` / `range` ceiling validation, and pairwise `.bin` address-overlap checks.
- **Raw `.bin` Flash Verification:** Extended the **Verify Flash** tab (`probe-rs verify`) with format selection, base address, and `--skip` support for raw binary images.
- **Modular English & Simplified Chinese Documentation:** Separated `README.md` (English) and `README.zh-CN.md` (Simplified Chinese) into dedicated landing pages linked to mirrored guides under `docs/en/` and `docs/zh-CN/`.

### Changed

- **Safe Sector-Preserving Defaults & Offline Flash Manager:** Defaulted custom image flashing to `--restore-unwritten` so writing small `.bin` regions preserves untouched bytes sharing the same Flash sector; enforced first-step-only `--chip-erase` and final-step-only `--reset` across multi-image batches; deferred debug-probe selection to execution so the Flash Manager can open offline to inspect Flash layouts, generate manifests, and validate addresses.

### Fixed

- **Custom Target YAML Parsing & Dark-Theme UI Polish:** Added zero-indent `serde_yaml` / `target-gen` sequence parsing, writable `!Generic` RAM region recognition, strict `target-gen pack` output filtering in non-empty directories, custom YAML launch-guard support, and JetBrains native `JBSplitter` dividers in the Custom Target Hub.

## [0.4.0] - 2026-12-22

### Added

- **One-Way `.cargo/config.toml` Runner Sync & Bidirectional `probe-rs` Arguments:** Automatically parses `probe-rs` `runner` definitions from `.cargo/config.toml` into ChipProbe run configurations one-way (IDE edits never modify `config.toml`), and exposes a collapsible **Advanced probe-rs options** section with a full-width editable `probe-rs arguments` field bidirectionally synced with the GUI target, bus, flashing, exception, and custom chip YAML controls.
- **Custom Chip Description YAML (`--chip-description-path`):** Supports custom `probe-rs` target YAML files across Run, Debug (DAP `chipDescriptionPath`), Flash, Verify, Erase, Readback, and target diagnostics, bypassing the built-in chip catalog check when a custom YAML is supplied.
- **Read-Only Verify Flash Tool:** Added a dedicated **Verify Flash** tab to the Flash tools dialog running `probe-rs verify` to compare on-chip Flash against an ELF, BIN, or HEX image without modifying memory.

### Changed

- **Streamlined Smart Debug Workflow:** Enabled `--preverify` (**Skip unchanged regions**) by default so **Debug** automatically compares on-chip Flash with the compiled ELF and skips reflashing when identical. Streamlined the ChipProbe sidebar toolbar to a single smart **Debug** button, moved non-resetting **Attach Running (No Reset)** into the firmware right-click context menu, and added descriptive hover tooltips.

### Fixed

- **Write-Safe EDT Modality for Document Saves & Run Actions:** Replaced `ModalityState.any()` with write-safe EDT modality (`ModalityState.defaultModalityState()` / `TransactionGuard`) across Cargo build document saves and run/debug launchers, preventing `Write-unsafe context!` exceptions in RustRover 2026.3+.
- **Explicit Exception-Catch Flags for `probe-rs >= 0.28`:** Emits `--no-catch-reset` and `--no-catch-hardfault` when unchecked so disabled exception catches are respected on `probe-rs 0.28+` where catching is enabled by default.
- **Embassy & `noreturn` Stepping Hardening:** Stops `SourceStepping` and `StepOutPlan` immediately when `probe-rs` halts without advancing PC (such as stepping over `#[embassy_executor::main]` / `DW_AT_noreturn` `__cortex_m_rt_main`) instead of retrying up to 32 times, stops Step Over cleanly when an Embassy async task yields at `.await` into `SyncExecutor::poll` / `Executor::run` WFE (including LTO-inlined executor stacks), and prints actionable console hints.
- **Full-Row Sidebar Right-Click Selection:** Fixed right-clicking on the blank right half of a ChipProbe explorer row so the firmware context menu (including **Attach Running (No Reset)**) reliably appears.

## [0.3.3] - 2026-12-22

### Changed

- **Inline Searchable Target Chip Field:** Replaced the target chip combo box and separate **Find chip** button in Run/Debug configurations with an inline searchable chip selector that filters the built-in `probe-rs` chip catalog live by chip name or family while typing, with keyboard (`Up`/`Down`/`Enter`/`Escape`) and mouse selection.

### Fixed

- **Text Editing & Caret Preservation After Apply:** Preserved cursor position and prevented unwanted text selection or rewinding when `Apply` or `resetFrom` runs across Run/Debug configuration text fields (build command, custom ELF, SVD path, `probe-rs` path, target chip) and **Settings | Tools | ChipProbe Debugger** path inputs (`.env` file and custom `probe-rs` path), including when the chip catalog finishes loading asynchronously mid-keystroke.
- **Non-Blocking EDT Configuration Validation:** Stopped synchronously loading an uncached `probe-rs` chip catalog on the Swing Event Dispatch Thread during editor snapshots; missing catalogs load asynchronously in the editor while full validation runs on the background runner thread.

## [0.3.2] - 2026-12-15

### Added

- **Linker-Script Memory Layout & Formatted ELF Usage Table:** Parses `MEMORY` regions from project and Cargo build-script linker scripts (including `memory.x` and `flip-link` inverted RAM layouts), matches ELF section VMAs and LMAs to each region, and prints an aligned English memory usage table in the Build window and monospace ELF usage dialog.
- **DWARF + ARM/Thumb Fast Inline Step Over:** Added a lightweight pure-Kotlin DWARF v2–v5 and ARM/Thumb-2 control-flow exit analyzer that jumps cleanly across heavily LTO-inlined HAL/library calls in a single **Step Over (F8)** via temporary hardware breakpoints, automatically excluding unreachable `DW_AT_noreturn` panic blocks and supporting `IT` blocks and bounded jump tables.
- **Native Library Frame Filter & Virtual Inline Step Into:** Enabled RustRover's built-in **Hide Frames from Libraries** Frames-panel toggle (`isLibraryFrameFilterSupported()`) and added GDB/LLDB-style virtual inline **Step Into (F7)** so entering a function whose first post-prologue statement is inlined stops at the entered function first before stepping into the inlined callee on the next F7.

### Fixed

- **XDebugger GUI Frame Selection on Step Over:** Unified `ProbeRsExecutionStack.getTopFrame()` and `computeStackFrames(0..N)` onto the same displayed stack sequence so RustRover's Frames view no longer overrides Step Over navigation into inlined Cargo dependency files (`primask.rs`, `gpio.rs`, `usart/mod.rs`), while keeping displaced inline library frames grayed and individually selectable below row 0. Also fixes multi-page (>50 frames) stack streaming and skips intermediate DWARF `line = 0` instructions inside the same physical frame.
- **Standard Stepping Semantics & Clicked-Frame Capture:** Separated **Force Step Into** (`Alt+Shift+F7`, statement-level without skip filters) from the dedicated toolbar/disassembly **Step Instruction** action, captured manually clicked Frames rows via `XDebugSessionListener.beforeSessionResume()`, classified Cargo registry/git crates and build-script `target/.../build/.../out/` files as external libraries, and suppressed noisy reset-assembly `Step error` adapter messages while auto-filtering.
- **No-Flash Launch Entry Breakpoints:** Keeping **Session mode = Launch** with **Reflash firmware before Run/Debug** unchecked now sends `DAP launch` with `flashingEnabled = false` so the MCU resets cleanly from startup and hits `#[cortex_m_rt::entry]` / `main()` breakpoints without touching Flash, while **Attach (no flash)** remains non-resetting for live targets.
- **Disassembly Auto-Focus & Multi-Language UI Alignment:** Automatically opens and highlights the current PC in the Disassembly view when halted without local source (with PC-register fallback and clarified **Halt at reset vector** wording), and aligned rows and checkbox grids across the Run Configuration editor, Settings page, and dialogs for both English and Simplified Chinese.

## [0.3.1] - 2026-12-11

### Added

- **Project Default Probe & Multi-Probe Picker:** Selecting a project default probe syncs across all ChipProbe run configurations following the default. When multiple debug probes are connected and no probe is specified, ChipProbe opens a probe picker dialog instead of stalling on interactive CLI input. The closed probe selector now displays the probe name alongside its grayed ID.
- **Pre-Launch ELF Compatibility Check:** Validates the ELF architecture, load addresses, and memory ranges against the selected chip before flashing or starting DAP, preventing cross-architecture flash verification failures and hung sessions.
- **Attach Logs (No Flash) & No-Flash Debug Mode:** Added a dedicated **Attach Logs (No Flash)** action (`probe-rs attach`) to the ChipProbe sidebar toolbar and context menu to view live RTT/defmt logs without rebuilding, erasing, flashing, or resetting the MCU. Disabling **Reflash firmware before Run/Debug** skips automatic rebuilds when the ELF exists, displays a `[No Flash]` badge, and safely routes no-flash Debug sessions through DAP `attach`.
- **Configurable Rust Source Stepping Filter:** Added a default-on **Skip Rust stdlib and unmapped frames while stepping** setting under **Settings | Tools | ChipProbe Debugger**.

### Fixed

- **DAP Timeout & Clean Session Recovery:** Added request timeout handling and clean session teardown so failed launches or disconnected probes no longer leave the Debug toolbar frozen with disabled buttons.
- **Cross-File Stepping & Automatic Editor Focus:** Pre-resolves workspace, Cargo member, and local `rust-src` paths before reporting stops, coalesces duplicate `probe-rs 0.32` `step` + `breakpoint` stops at the same PC, reliably opens and focuses target source files on Step Into and Step Out, and prints clear halt summaries (function, relative file:line, PC, and stop reason) in the Debug console.
- **Console Severity Colors & Terminal Sanitization:** Stops `probe-rs` non-error `stderr` output (`WARN`, `Finished`, flashing progress) from turning red across Build, Run, Attach, Flash, Reset, Info, and Debug consoles while keeping real errors highlighted in red. Strips OSC, non-SGR CSI cursor/erase sequences, carriage-return progress artifacts, and raw ANSI codes from Cargo warning node details, preserving UTF-8 and Chinese text cleanly.
- **Build Command Clarity & Probe Row Layout:** Renamed the Cargo field label to **Build command** with a tooltip and specific guidance when `run` / `cargo run` is entered, kept `--package` flag consistency, and compacted the probe action buttons so narrow Run Configuration dialogs never clip them.

## [0.3.0] - 2026-12-10

### Added

- The ChipProbe sidebar shows connected probes and saved run configurations. Selecting a configuration updates the main toolbar. Create, duplicate, edit or delete configurations in the sidebar to keep separate feature variants of the same firmware.
- ChipProbe uses `cargo metadata --format-version 1 --no-deps` to discover firmware binaries in mixed workspaces, with a TOML fallback when metadata is unavailable. The first project open imports firmware configurations automatically. Use **Import Cargo Targets** to add newly discovered binaries later.
- An expandable Cargo command field accepts package, binary, target, profile and feature options. Existing configurations migrate automatically. A custom ELF can be used with an empty command when the Cargo Build before-launch task is disabled.
- Choose English, Simplified Chinese or the IDE language under **Settings | Tools | ChipProbe Debugger**. Applying the setting updates the sidebar immediately.

### Fixed

- The toolbar displays the profile specified by `--profile` or `--release`. Removing the flag restores the saved toolbar profile. Refreshing probes preserves edited configurations.
- Run configurations and the flash manager validate chip names against the selected `probe-rs` catalog when available and accept differences in letter case.
- ELF size reports read the linked RAM origin and capacity from `_ram_start` and `_ram_end` when both symbols are present. This accounts for feature-selected memory layouts and keeps total physical RAM visible when the chip memory map is available.

## [0.2.2] - 2026-12-08

### Fixed

- Standalone hardware commands now use the public `AsyncProgramRunner` and `CommandLineState` pipeline. A `ProcessListener` cleans up temporary files on exit. This removes the internal `RunProfileStarter` and process-handler API usages flagged by JetBrains Marketplace Verifier 1.410. Repeating an erase still requires a new confirmation.

## [0.2.1] - 2026-12-08

### Changed

- Stops in inlined standard-library code select the nearest available workspace frame. The debugger shortens long generic names, displays multiline values on one line and identifies Embassy executor wait states.
- ELF build reports show the bytes used and capacity of each RAM region occupied by the firmware, alongside total chip RAM when the target memory map is available.
- The Peripherals view highlights changed core registers and shows whether the target is running or halted. The Memory view keeps full addresses visible.
- Run configurations show the active Cargo profile, and settings let you copy the resolved `probe-rs` path. The terminal guide stays silent while the managed environment remains empty and reports when the last variables are removed.

### Fixed

- **Step Out** uses the caller’s return address on supported Thumb targets to avoid overshooting into a later loop iteration, and skips intermediate stops in inlined Rust code.
- The debugger skips automatic navigation into oversized Rust standard-library macro files that could exhaust IDE memory.
- Flash capacity and half-chip erase ranges follow program flash banks on supported STM32 targets. The flash readback format selector stays visible even at minimum dialog width.
- Fixed the missing Run tab ID warning when launching standalone hardware commands.
- The RTT console opens source locations embedded in probe-rs 0.32 defmt output, including unambiguous workspace-member paths and paths containing parentheses. It reports unresolved locations.

## [0.2.0] - 2026-12-07

### Added

- ChipProbe discovers firmware binaries across Cargo workspace members, honors `default-members` and `default-run`, and inherits parent `.cargo/config.toml` and `Embed.toml` settings. Existing 0.1.0 run configurations migrate automatically.
- The target chip selector searches more than 4,300 models by chip or series name, using the catalog from the selected `probe-rs` installation.
- A native **Cargo Build** task runs before launch and streams compiler output to the IDE Build tool window. With a ChipProbe configuration selected, use the main toolbar to switch between `dev`, `release`, and custom Cargo profiles, then build the selected firmware binary with **Build**.
- Project environment variables sync to ChipProbe, the IDE terminal, official Cargo run configurations, and Rust settings for Cargo, external linters, and rustfmt. Manual entries take precedence over project `.env` files, which take precedence over existing IDE and system values. ChipProbe watches `.env` for changes and offers a guide when a terminal opens. Explicit variables in official Cargo run configurations retain priority.
- **Settings | Tools | ChipProbe Debugger** now manages project environment variables and the `probe-rs` toolchain. Download an IDE-managed copy in one click or select a local executable.
- The Flash manager supports full-chip erase, erase of sectors in a selected address range, and firmware readback to a file.
- Two-stage MCU diagnostics inspect the SWD or JTAG bus with `probe-rs info --verbose` and confirm communication with the selected chip using a 32-bit `probe-rs read --format simple-hex` memory read.
- Successful firmware builds report Flash and RAM usage from the ELF. Cortex-M debug configurations can catch the HardFault and Reset exception vectors.

### Changed

- Cargo progress output uses RustRover’s native Cargo colors. Crate names return to the normal foreground after a status label, and the Build window strips OSC-8 hyperlink control sequences.
- ChipProbe context actions resolve package manifests to their default binary and appear on Rust source files only at firmware binary entry points. Unit tests, `#[cfg(test)]` modules, and other test contexts retain the official Cargo actions.

### Fixed

- Replaced JetBrains 2026.3+ API usages marked `@ScheduledForRemoval`, `@Deprecated`, `@Experimental`, or `@Internal`. Local Marketplace compatibility checks reported zero warnings for these API categories.
- Refreshing debug probes now updates the selector while the modal **Run/Debug Configurations** dialog is open.
- Fixed an interaction with `DefaultExecutionTarget` that hid the toolbar’s Cargo profile selector for ChipProbe configurations.

## [0.1.0] - 2026-12-07

### Added
- Right-sidebar **ChipProbe** Target & Probe Explorer with an original 42-SVG ExpUI light/dark hardware icon suite.
- Full `probe-rs dap-server` visual debugging engine compatible with JetBrains 2026.3+ Split Debugger (`XDebugSessionBuilder`).
- One-click Cargo pre-build, Flash download, hot Attach without reset/erase, Hardware NRST Reset, Chip Erase, and native ANSI color console output.
- Source line hardware breakpoints (with constant-folded line snapping fallback), function symbol breakpoints, DWT data watchpoints, and instruction-level stepping.
- Multi-core call stack backtrace, multi-radix (`Dec` / `Hex` / `Bin`) variable tree, Watches/Hover evaluation, and live `Set Value`.
- Real-time multi-channel **RTT / defmt** console with severity level filtering, keyword search, clickable `file:line` navigation, and host-to-target REPL input.
- **Peripherals** view combining CPU Core Registers diff table with an interactive **CMSIS-SVD** peripheral bitfield viewer/writer and read-side-effect guards.
- **Memory & Faults** view featuring Hex + ASCII editor with 500ms halt-less Live Watch polling, ARM/RISC-V Disassembly, and one-click Cortex-M HardFault (`CFSR` / `HFSR` / `MMFAR` / `BFAR`) analyzer.
