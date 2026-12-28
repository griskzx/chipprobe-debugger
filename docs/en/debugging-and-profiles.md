# Debugging, Stepping & Cargo Profiles

[Back to README](../../README.md) | [简体中文](../zh-CN/debugging-and-profiles.md)

## Debugging Capabilities

ChipProbe integrates directly with JetBrains `XDebugger` (compatible with 2026.3+ Split Debugger):

- **Breakpoints & Watchpoints**: Gutter hardware line breakpoints, function symbol breakpoints, and DWT data watchpoints (`Read` / `Write` / `Read or write`).
- **Smart Stepping**:
  - DWARF v2–v5 + ARM/Thumb-2 fast inline **Step Over (F8)** jumps cleanly across heavily LTO-inlined HAL/library calls in a single step.
  - Virtual inline **Step Into (F7)** and statement-level **Force Step Into (`Alt+Shift+F7`)** separate source stepping from **Step Instruction** in Disassembly.
  - Just My Code by default: both **Step Over (F8)** and **Step Into (F7)** skip third-party crates and Rust stdlib unless **Allow stepping into third-party crates and Rust stdlib** is enabled under **Settings | Tools | ChipProbe Debugger**, while paused **Frames** inspection and RustRover's native **Hide Frames from Libraries** toggle remain available.
- **Exception Catching**: Independently toggle Cortex-M **HardFault** and **Reset** vector catching in Run/Debug configurations.
- **Embedded Debug Tabs**:
  - **`RTT / defmt`**: Multi-channel log viewer, severity filtering, keyword search, clickable `file:line` navigation, and downlink input.
  - **`Peripherals`**: Core register change highlights + interactive CMSIS-SVD bitfield viewer/writer with `readAction` side-effect guards.
  - **`Memory & Faults`**: Hex + ASCII memory editor, 500 ms halt-less Live Watch, ARM/RISC-V Disassembly around `PC`, and 1-click Cortex-M `CFSR` / `HFSR` / `MMFAR` / `BFAR` fault decoding.

> **Why source debugging requires `.elf`**: Raw `.bin` and Intel `.hex` files contain only flash bytes (and addresses for `.hex`) without DWARF debug tables. Always point Debug configurations to the `.elf` produced by Cargo/your compiler; use the [Custom Flash Image tool](custom-flash-images.md) for flashing `.bin` / `.hex` packages or test fixtures.

---

## Cargo Profile & Optimization Guide

In embedded Rust, `[profile.*]` settings in `Cargo.toml` directly determine **Flash size, stepping linearity, breakpoint accuracy, and local variable visibility**. Enabling aggressive optimization (`opt-level = "z"` + `lto = true`) inside `[profile.dev]` causes cross-crate inlining and instruction reordering, resulting in jumping cursors or `<optimized out>` variables.

### Recommended `Cargo.toml` Profile Setup

A practical layout for small-Flash MCUs (e.g., 64–128 KiB) that keeps dependencies compact while preserving linear line-by-line stepping in your own crates:

```toml
[profile.dev]
debug = 2            # Full DWARF symbols (stored only in host ELF, zero chip Flash/RAM cost)
opt-level = 0        # Keep workspace code unoptimized for linear stepping (use 1 if Flash is tight)
lto = false          # Keep dev builds incremental and avoid cross-crate inlining

[profile.dev.package."*"]
opt-level = "z"      # Optimize third-party dependencies (HAL / Embassy / cortex-m) for size

[profile.release]
debug = 2            # Keep symbols for probe-rs / defmt / crash backtraces (zero Flash cost)
opt-level = "z"      # Optimize for minimum Flash size (or 2 / 3 for compute performance)
lto = true           # Fat LTO for smallest release binaries
codegen-units = 1    # Maximum cross-module optimization (slower build, release only)
```

> **Avoid `lto = true` in `[profile.dev]`**: Fat LTO disables Cargo incremental compilation, slows edit-rebuild cycles, and inlines `opt-level = "z"` dependencies directly into your workspace functions.

### Profile Parameter Reference

| Setting | Common Values | Effect on Flash Size & Debugging |
| :--- | :--- | :--- |
| **`opt-level`** | `0`, `1`, `2`, `3`, `"s"`, `"z"` | `0` gives linear stepping and full local variables at the largest Flash cost; `1` is a balanced fallback; `2`/`3`/`"s"`/`"z"` inline heavily and may cause variables to appear `<optimized out>`. |
| **`debug`** | `false` (`0`), `"line-tables-only"`, `1`, `2` (`true`) | **DWARF data stays on the host `.elf` and is never flashed to the MCU.** Keep `debug = 2` for both `dev` and `release` so breakpoints, variables, and `defmt` backtraces work reliably. |
| **`lto`** | `false`, `"thin"`, `true` (`"fat"`) | Keep `false` in `dev` for fast incremental builds and clean call boundaries; use `"thin"` or `true` in `release`. |
| **`[profile.dev.package."*"]`** | `opt-level = "z"` | Compresses external crates while keeping your own workspace code easy to step through. |
| **`codegen-units`** | `1` – `256` | Setting `1` reduces Flash size further at the cost of link/compile time; recommended for `release` only. |
| **`strip`** | `"none"` (default) | **Do not enable `strip`** on embedded targets — stripping removes DWARF and RTT/`defmt` symbols needed for debugging and log decoding. |

---

## Embassy & Async Debugging Tips

- **Where to place startup breakpoints**: `#[embassy_executor::main]` expands into a `noreturn` wrapper that starts the executor; your async code lives in a state machine polled by the executor. Place breakpoints **inside the body of `async fn main`** and press **Resume (`F9`)**.
- **Stepping across `.await`**: When an `.await` returns `Poll::Pending`, the task yields back to the executor (`wfe`). Place a breakpoint on the line **after `.await`** and press `F9`, or use **Run to Cursor (`Alt+F9`)**.
- **Hardware breakpoint limits**: Cortex-M0+ targets (e.g., STM32G0) often have only 4 FPB hardware breakpoint slots, and stepping temporarily borrows a slot. Keep 1–2 active breakpoints during intensive stepping sessions.

### Official Rust References

- Cargo Book — Profiles: <https://doc.rust-lang.org/cargo/reference/profiles.html>
- Cargo Book — Profile Overrides: <https://doc.rust-lang.org/cargo/reference/profiles.html#overrides>
- The Embedded Rust Book: <https://docs.rust-embedded.org/book/>
