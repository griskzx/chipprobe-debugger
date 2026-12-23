# Getting Started & Run Configurations

[Back to README](../../README.md) | [简体中文](../zh-CN/getting-started.md)

## Prerequisites

- **RustRover 2026.3+** (or a compatible JetBrains IntelliJ Platform 2026.3+ IDE with the Rust plugin).
- **`probe-rs >= 0.30`** installed on your system `PATH` (`probe-rs --version`), or downloaded in one click from **Settings | Tools | ChipProbe Debugger**.

---

## Automatic Cargo Discovery & One-Way Runner Sync

When you open an embedded Rust workspace:

1. ChipProbe scans Cargo workspace members via `cargo metadata` (with a TOML fallback), automatically honoring inherited `.cargo/config.toml` and `Embed.toml` settings.
2. On first open, discovered firmware binaries are imported into the right-sidebar **ChipProbe** explorer. To import binaries added later, click **Import Cargo Targets** in the sidebar toolbar.
3. **One-way `.cargo/config.toml` runner sync**: If your project defines `runner = "probe-rs run --chip ..."` in `.cargo/config.toml`, ChipProbe imports those defaults (chip, protocol, speed, custom `--chip-description-path`, erase/verify flags, extra CLI options) into run configurations without ever modifying `.cargo/config.toml`. Manual IDE overrides are preserved across syncs.
4. Inside any ChipProbe Run/Debug Configuration, expand **Advanced probe-rs options** to edit the live `probe-rs arguments` box — edits stay bidirectionally synchronized with the structured GUI controls.

---

## Right-Sidebar `ChipProbe` Explorer

Open the **ChipProbe** tool window on the right sidebar to see:

- **Debug Probes**: Connected USB probes (ST-Link, J-Link, CMSIS-DAP, ESP USB-JTAG, etc.). Click a probe or use the context menu (**Pin Probe**) to set a shared default probe across all configurations in the project. When multiple probes are connected and none is selected, ChipProbe opens a probe picker instead of hanging on interactive CLI prompts.
- **Run Configurations**: Saved firmware presets synchronized with the main IDE toolbar. Duplicate configurations to keep separate feature or memory-layout variants of the same binary.

### Firmware Actions

| Action | Behavior |
| :--- | :--- |
| **Build** | Runs Cargo with the selected toolbar profile (`dev`, `release`, or custom Cargo profile), streams colored diagnostics to the **Build** window, and prints a linker-aware ELF Flash & RAM usage table. |
| **Run** | Builds (when enabled), flashes according to configuration, and streams `probe-rs run` RTT/defmt output. |
| **Debug** | Smart Debug: enabled with `--preverify` by default so unchanged firmware skips reflashing while still resetting from entry and launching a full DAP debug session. |
| **Attach Running (No Reset)** *(context menu)* | Connects DAP directly to a running MCU without rebuilding, flashing, or resetting. |
| **Attach Logs (No Flash)** | Runs `probe-rs attach` to stream live RTT/defmt logs without rebuilding, erasing, flashing, or resetting. |
| **Download to Flash** | Flashes the built ELF via `probe-rs download` without starting a debug session. |
| **Firmware Flash and RAM Usage** | Analyzes ELF sections against the chip memory map and linker scripts (`memory.x`, `flip-link`, etc.). |

### Hardware Tools Menu

Click the **Hardware Tools** dropdown in the sidebar toolbar (or right-click anywhere in the explorer):

- **Reset Target** (`probe-rs reset`)
- **Flash Custom Image (`.bin` / TOML)…** — Flash raw `.bin` / `.hex` / `.elf` / `.uf2` images or a `chipprobe-flash.toml` batch ([guide](custom-flash-images.md))
- **Erase, Read Back or Verify Flash…** — Full-chip, half-chip, or custom-range erase (`--restore-unwritten`), Flash dump to `.bin`/`.hex`, and read-only `probe-rs verify`
- **Check Target Connection** — Two-stage sniffer (`probe-rs info --verbose` + 32-bit `probe-rs read`)
- **Probe and SWD Diagnostics** — Verbose bus inspection
