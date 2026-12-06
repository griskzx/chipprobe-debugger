# ChipProbe Debugger

Visual embedded Rust hardware debugger plugin for **RustRover** (and JetBrains IntelliJ Platform IDEs), interfacing with a locally installed [`probe-rs`](https://probe.rs) CLI & DAP server.

> *Disclaimer: Independent community-crafted plugin, unaffiliated with JetBrains or the official `probe-rs` project.*

<!-- Plugin description -->
Visual embedded Rust hardware debugger plugin for JetBrains IDEs (such as RustRover), interfacing with a locally installed <code>probe-rs</code> CLI &amp; DAP server.<br/>
<p><i>Independent community-crafted plugin, unaffiliated with JetBrains or the official probe-rs project.</i></p>
<ul>
    <li><b>Right-Sidebar ChipProbe Explorer</b>: Auto-detects connected debug probes (ST-Link, J-Link, CMSIS-DAP, ESP USB-JTAG) and embedded Cargo targets (<code>.cargo/config.toml</code> &amp; <code>Embed.toml</code>)</li>
    <li><b>One-Click Flash &amp; Control</b>: Cargo pre-build, Flash download, hot Attach without reset/erase, Hardware NRST Reset, and Chip Erase with full ANSI color console output</li>
    <li><b>Native Visual Debugging</b>: Gutter source hardware breakpoints, function breakpoints, DWT data watchpoints, assembly instruction stepping, multi-core call stacks, Dec/Hex/Bin variables, Watches, and live Set Value</li>
    <li><b>Real-Time RTT &amp; defmt Console</b>: Multi-channel streaming with severity level filtering, clickable <code>file:line</code> source navigation, and host-to-target REPL input</li>
    <li><b>Peripherals &amp; CMSIS-SVD Bitfields</b>: CPU Core Registers diff view plus interactive SVD peripheral bitfield tree with live hardware read-modify-write and read-side-effect guards</li>
    <li><b>Memory, Disassembly &amp; Fault Analyzer</b>: Hex + ASCII memory editor with halt-less 500ms Live Watch polling, ARM/RISC-V disassembly view, and one-click Cortex-M HardFault (<code>CFSR</code> / <code>HFSR</code> / <code>MMFAR</code> / <code>BFAR</code>) decoder</li>
</ul>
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

## 核心特性 (Features Overview)

1. **右侧边栏 `ChipProbe` 探针与目标浏览器**
   - 自动扫描工作区下的 `.cargo/config.toml`、`Embed.toml` 与 `Cargo.toml`，识别芯片型号（`--chip`）、编译三元组（`target`）与全部 `[[bin]]` 固件目标。
   - 一键支持 **Run**、**Debug（编译 + 烧录 + 调试）**、**Attach（不复位不擦除热挂载）**、**Flash Download**、**MCU 硬件复位**、**全片擦除** 与 `probe-rs info` SWD 链路诊断。
2. **原生 `XDebugger` 可视化调试（兼容 2026.3+ Split Debugger）**
   - 支持编辑器行号旁红点硬件断点、函数符号断点与 DWT 数据观察点。
   - 支持多核调用栈回溯、源码级单步、汇编指令级单步（Step Instruction）、多进制变量展示（`Dec` / `Hex` / `Bin`）、表达式求值与暂停时在线改值（`Set Value`）。
3. **三大嵌入式专业调试视图**
   - **`RTT / defmt`**：自动完成 RTT 通道握手，支持多通道标签、日志级别过滤、关键词检索、点击源码行号跳转及下行指令输入。
   - **`Peripherals`（核心寄存器 + CMSIS-SVD 位域树）**：单步变动标红、按位域解码枚举语义、读-改-写（RMW）安全写回，并自动拦截具有读取副作用（`readAction`）的寄存器。
   - **`Memory & Faults`**：Hex + ASCII 内存在线读写（含 500ms 不停机 **Live Watch** 轮询）、当前 `PC` 附近 ARM/RISC-V 反汇编流，以及一键解码 21 种 Cortex-M `CFSR`/`HFSR` 硬件异常。

---

## Prerequisites & Local Build

1. Install [`probe-rs`](https://probe.rs/docs/getting-started/installation/) (`>= 0.30`) and verify `probe-rs --version` is on your `PATH`.
2. Build or launch the isolated sandbox IDE with JDK 21+:

```powershell
# Build installable plugin archive -> build/distributions/chipprobe-debugger-0.1.0.zip
.\gradlew.bat buildPlugin

# Run unit & protocol tests
.\gradlew.bat test

# Launch isolated sandbox RustRover with ChipProbe Debugger preloaded
.\gradlew.bat runIde
```

## License

Dual-licensed under either of:

- **Apache License, Version 2.0** ([LICENSE-APACHE](LICENSE-APACHE) or <http://www.apache.org/licenses/LICENSE-2.0>)
- **MIT License** ([LICENSE-MIT](LICENSE-MIT) or <http://opensource.org/licenses/MIT>)

at your option.
