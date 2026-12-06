<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# ChipProbe Debugger Changelog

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
