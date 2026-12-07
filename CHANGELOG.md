<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# ChipProbe Debugger Changelog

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
