# ChipProbe Debugger

Visual embedded Rust hardware debugger plugin for **RustRover** (and JetBrains IntelliJ Platform IDEs), using the [`probe-rs`](https://probe.rs) CLI and DAP server.

> *Disclaimer: Independent community-crafted plugin, unaffiliated with JetBrains or the official `probe-rs` project.*

<!-- Plugin description -->
<p>Build, flash and debug embedded Rust firmware in RustRover and compatible JetBrains IDEs using the <code>probe-rs</code> CLI and DAP server.</p>
<p><i>Independent community-crafted plugin, unaffiliated with JetBrains or the official probe-rs project.</i></p>
<ul>
    <li><b>Find firmware and hardware.</b> Discover binaries across Cargo workspace members using inherited <code>.cargo/config.toml</code> and <code>Embed.toml</code> settings. Select a connected probe and search over 4,300 chip variants by name or family.</li>
    <li><b>Build from the toolbar.</b> Select a ChipProbe configuration and a <code>dev</code>, <code>release</code> or custom Cargo profile. The Build button and the Cargo Build before-launch task stream compiler output to the Build tool window and report ELF flash and RAM usage.</li>
    <li><b>Share project environment variables.</b> ChipProbe watches project <code>.env</code> files and applies manual entries with higher priority. New IDE terminals, Cargo run configurations, Rust build and lint tools, and Rustfmt can use the same values. Explicit Cargo run-configuration variables take precedence.</li>
    <li><b>Inspect the MCU connection and manage flash.</b> Inspect the debug bus and confirm a selected MCU with a memory read. Flash firmware, attach to a running target, reset the MCU, erase the whole chip or a selected address range, or export flash contents to a file.</li>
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

## 核心特性 (Features Overview)

1. **Cargo 工作区与目标选择**
   - 自动发现各成员包的固件入口，继承上层 `.cargo/config.toml` 和 `Embed.toml`，识别目标芯片、编译三元组与工作区共享的 ELF 产物。可从包的 `Cargo.toml` 或固件入口创建运行配置，测试上下文保留官方 Cargo 操作。
   - 在右侧 **ChipProbe** 浏览器中选择已连接的探针。在运行配置的芯片选择器中，可按型号或系列检索 `probe-rs` 的 4,300 多款目标芯片。
2. **工具栏构建与启动**
   - 选中 ChipProbe 配置后，可在主工具栏切换 `dev`、`release` 或自定义 Cargo profile。点击 **Build** 即可构建当前固件，**Build** 工具窗口会实时显示 Cargo 输出与编译诊断，并在成功构建后报告 ELF 的 Flash 和 RAM 占用。
   - **Before Launch** 中的 **Cargo Build** 任务默认启用，旧版配置自动迁移。**Run** 和 **Debug** 可在构建后启动固件，**Attach** 支持跳过编译、复位与擦除，直接挂载运行中的 MCU。
3. **工程环境与 probe-rs 工具链**
   - 在 `Settings | Tools | ChipProbe Debugger` 中管理手动变量、额外的 `.env` 文件和 `probe-rs`。同名变量按 **手动输入 > 工程 `.env` > 原有环境** 的顺序生效。更新 `.env` 后，ChipProbe 会自动同步到 IDE 终端、官方 Cargo 运行配置以及 Rust 构建、External Linters 和 Rustfmt 设置。官方 Cargo 配置中显式填写的变量优先。
   - 终端启动提示可打开环境说明或新建标签页。在新终端中可用 `echo $变量名` 验证，也可在已打开的 POSIX 终端从工程根目录执行 `. ./.idea/chipprobe/chipprobe-env.sh` 加载新增和更新的值。
4. **Flash 管理与连接诊断**
   - 可下载固件、硬件复位、整片擦除、按地址区间擦除，或将片上 Flash 回读导出到文件。
   - 先用 `probe-rs info --verbose` 探测总线拓扑，选定芯片后再用 `probe-rs read --format simple-hex` 读取一个 32 位字确认握手。报告分别给出探针状态、目标响应与诊断日志。
5. **原生 `XDebugger` 可视化调试（兼容 2026.3+ Split Debugger）**
   - 支持编辑器行号旁红点硬件断点、函数符号断点与 DWT 数据观察点。
   - 支持多核调用栈回溯、源码级单步、汇编指令级单步（Step Instruction）、多进制变量展示（`Dec` / `Hex` / `Bin`）、表达式求值与暂停时在线改值（`Set Value`）。
   - 可在运行配置中分别选择捕获 Cortex-M `HardFault` 和 `Reset`，让调试器在异常入口暂停。
6. **嵌入式调试视图**
   - **`RTT / defmt`** 支持多通道日志、级别过滤、关键词检索、源码行号跳转及下行指令输入。
   - **`Peripherals`** 标出核心寄存器的单步变化，并提供 CMSIS-SVD 位域树、枚举解码和读改写操作。读取具有副作用的寄存器时会检查 `readAction`。
   - **`Memory & Faults`** 支持 Hex + ASCII 内存读写、500 ms 不停机 Live Watch、当前 `PC` 附近的 ARM/RISC-V 反汇编，以及 Cortex-M `CFSR` / `HFSR` 等故障寄存器解码。

---

## Prerequisites & Local Build

For hardware sessions, use `probe-rs >= 0.30`. If it is on your system `PATH`, check it with `probe-rs --version`. Alternatively, open `Settings | Tools | ChipProbe Debugger` to download an IDE-managed copy in one click or select a custom local executable.

To build the plugin, set `JAVA_HOME` to the JetBrains Runtime bundled with RustRover 2026.3. On Linux or macOS, run the Gradle wrapper from the repository root.

```sh
bash ./gradlew clean test buildPlugin -x buildSearchableOptions --console=plain
```

The installable archive is `build/distributions/chipprobe-debugger-0.3.1.zip`. On Windows, use the PowerShell commands below.

```powershell
# Build the installable plugin archive
.\gradlew.bat buildPlugin

# Run unit & protocol tests
.\gradlew.bat test

# Launch isolated sandbox RustRover with ChipProbe Debugger preloaded
.\gradlew.bat runIde
```

## Acknowledgments

This plugin is developed in collaboration with **Antigravity** and **Codex**.

## License

Dual-licensed under either of:

- **Apache License, Version 2.0** ([LICENSE-APACHE](LICENSE-APACHE) or <http://www.apache.org/licenses/LICENSE-2.0>)
- **MIT License** ([LICENSE-MIT](LICENSE-MIT) or <http://opensource.org/licenses/MIT>)

at your option.
