# ChipProbe Debugger

**English** | [简体中文](README.zh-CN.md)

Visual embedded Rust hardware debugger plugin for **RustRover** (and JetBrains IntelliJ Platform IDEs), powered by the [`probe-rs`](https://probe.rs) CLI and DAP server.

> *Disclaimer: Independent community-crafted plugin, unaffiliated with JetBrains or the official `probe-rs` project.*

<!-- Plugin description -->
<p>Build, flash and debug embedded Rust firmware in RustRover and compatible JetBrains IDEs using the <code>probe-rs</code> CLI and DAP server.</p>
<p><i>Independent community-crafted plugin, unaffiliated with JetBrains or the official probe-rs project.</i></p>
<ul>
    <li><b>Find firmware and hardware.</b> Discover binaries across Cargo workspace members using inherited <code>.cargo/config.toml</code> and <code>Embed.toml</code> settings. Select a connected probe and search over 4,300 built-in chips or manage custom target YAMLs (CMSIS-Pack / <code>.FLM</code>).</li>
    <li><b>Build from the toolbar.</b> Select a ChipProbe configuration and a <code>dev</code>, <code>release</code> or custom Cargo profile. The Build button and the Cargo Build before-launch task stream compiler output to the Build tool window and report ELF flash and RAM usage.</li>
    <li><b>Share project environment variables.</b> ChipProbe watches project <code>.env</code> files and applies manual entries with higher priority. New IDE terminals, Cargo run configurations, Rust build and lint tools, and Rustfmt can use the same values. Explicit Cargo run-configuration variables take precedence.</li>
    <li><b>Inspect the MCU connection and manage flash.</b> Inspect the debug bus and confirm a selected MCU with a memory read. Flash ELF firmware or custom <code>.bin</code>/<code>.hex</code>/<code>.uf2</code> images and TOML manifests, attach to a running target, reset the MCU, erase the chip or an address range, read back flash, or verify flash read-only.</li>
    <li><b>Debug on the target.</b> Set hardware breakpoints and data watchpoints, step through source or disassembly, inspect multicore stacks, and catch Cortex-M HardFault and Reset exceptions. Follow RTT/defmt logs, inspect CMSIS-SVD peripheral registers and watch live memory.</li>
</ul>
<p>Use <a href="https://probe.rs">probe-rs</a> version 0.30 or later from your system <code>PATH</code>, or open <b>Settings | Tools | ChipProbe Debugger</b> to download an IDE-managed copy or select a local executable.</p>
<!-- Plugin description end -->

---

## Screenshots (Live STM32F439ZI Nucleo Hardware Session)

### 1. Right-Sidebar `ChipProbe` Explorer & Colored Flash Console
| Right-Sidebar Target & Probe Tree | Native ANSI Colored `probe-rs run` Output |
| :---: | :---: |
| ![ChipProbe Sidebar](docs/screenshots/01-chipprobe-sidebar.png) | ![Colored Run Console](docs/screenshots/02-colored-run-console.png) |

### 2. Hardware Breakpoints, `RTT / defmt`, `Peripherals` (CMSIS-SVD) & `Memory / Faults`
![Breakpoints, Variables & RTT](docs/screenshots/03-breakpoints-variables-rtt.png)

![Peripherals, SRAM Hex, Disassembly & Cortex-M Fault Analyzer](docs/screenshots/04-peripherals-memory-faults.png)

---

## Key Capabilities

- **Cargo Workspace & One-Way Runner Sync** — Discovers firmware binaries across Cargo workspace members, imports `probe-rs` runner options one-way from `.cargo/config.toml` (never modifying project files), and keeps the right-sidebar **ChipProbe** explorer synced with Run/Debug configurations.
- **Built-In & Custom Target Chips** — Inline searchable selector for 4,300+ built-in `probe-rs` chips, plus the **Custom Target Hub** for non-built-in MCUs via existing YAML files, ARM CMSIS-Pack (`.pack`), or standalone `.FLM` flash algorithms.
- **Custom `.bin` & TOML Manifest Flashing** — Flash single `.bin` / `.hex` / `.elf` / `.uf2` images at custom base addresses or run ordered multi-image batches from `chipprobe-flash.toml` (for Bootloader + packed App + test fixtures), with `--restore-unwritten` sector protection, overlap/limit validation, and `.bin` Flash verification.
- **Native `XDebugger` & Embedded Views** — Compatible with JetBrains 2026.3+ Split Debugger, featuring hardware breakpoints, DWT watchpoints, fast LTO-inline Step Over, multi-channel **RTT / defmt**, **CMSIS-SVD Peripherals**, **Memory Live Watch**, Disassembly, and **Cortex-M Fault Analyzer**.
- **Shared Project Environment & Managed Toolchain** — Unified `.env` + manual variable sync across ChipProbe, IDE terminals, Cargo configs, and Rust linters/rustfmt, plus 1-click IDE-managed `probe-rs` installation and English / Simplified Chinese UI switching.

---

## Documentation

| Guide | Topics Covered |
| :--- | :--- |
| [Getting Started & Run Configurations](docs/en/getting-started.md) | Installation, sidebar explorer, `.cargo/config.toml` one-way sync, Run / Debug / Attach / Attach Logs, and Flash tools |
| [Custom Binary & Manifest Flashing](docs/en/custom-flash-images.md) | Flashing raw `.bin` / `.hex` / `.elf` / `.uf2` images, `chipprobe-flash.toml` schema, relative-path resolution, safety checks, and `.bin` verification |
| [Custom Target Chips (YAML / `.pack` / `.FLM`)](docs/en/custom-targets.md) | Supporting non-built-in MCUs with `--chip-description-path`, CMSIS-Pack conversion, and `.FLM` synthesis via `target-gen` |
| [Debugging, Stepping & Cargo Profiles](docs/en/debugging-and-profiles.md) | Recommended `Cargo.toml` profiles, LTO/inline stepping, Embassy async tips, RTT/defmt, SVD peripherals, and Fault analysis |
| [Environment Variables & Toolchain](docs/en/environment-and-toolchain.md) | IDE-managed `probe-rs`, `.env` priority rules, terminal & Rust tool sync, and plugin language settings |

See also [CHANGELOG.md](CHANGELOG.md) for version history and [ARCHITECTURE.md](ARCHITECTURE.md) for contributor module boundaries.

---

## Prerequisites & Local Build

For hardware sessions, install `probe-rs >= 0.30` on your system `PATH` (`probe-rs --version`), or open **Settings | Tools | ChipProbe Debugger** to download an IDE-managed copy in one click.

To build from source, point `JAVA_HOME` to the JetBrains Runtime bundled with RustRover 2026.3+:

```sh
# Linux / macOS
bash ./gradlew clean test buildPlugin -x buildSearchableOptions --console=plain
```

```powershell
# Windows PowerShell
$env:JAVA_HOME = "D:\Jetbrains_programs\RustRover\jbr"
.\gradlew.bat buildPlugin
.\gradlew.bat test
.\gradlew.bat runIde
```

The installable archive is produced under `build/distributions/`.

## Acknowledgments

This plugin is developed in collaboration with **Antigravity** and **Codex**.

## License

Dual-licensed under either of:

- **Apache License, Version 2.0** ([LICENSE-APACHE](LICENSE-APACHE) or <http://www.apache.org/licenses/LICENSE-2.0>)
- **MIT License** ([LICENSE-MIT](LICENSE-MIT) or <http://opensource.org/licenses/MIT>)

at your option.
