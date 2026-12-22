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

## 调试编译配置建议 (Cargo Profile & Optimization Guide)

在嵌入式 Rust 中，固件的编译优化等级（`Cargo.toml` 中的 `[profile.*]`）会直接决定 **Flash 体积、单步调试体验（步过/步入/步出）、断点命中率以及变量可见性**。如果连 `dev` 调试模式都开启了高优化（例如 `opt-level = "z"` + `lto = true`），编译器会像 C/C++ 的 `-Os -flto` 一样进行跨 crate 内联与指令重排，导致单步光标跳跃或局部变量显示 `<optimized out>`。

### 推荐 `Cargo.toml` 配置

兼顾 **小容量 MCU Flash（如 64–128 KiB）** 与 **流畅单步调试** 的实用写法：第三方依赖按体积压缩，自己的业务 crate 保持不优化并关闭 `dev` 阶段 LTO：

```toml
[profile.dev]
debug = 2            # 保留完整 DWARF 调试符号（仅存放在电脑端 ELF 中，不占芯片 Flash/RAM）
opt-level = 0        # 自己代码不优化，逐行单步最线性；若 Flash 实在放不下可改为 1
lto = false          # 调试期关闭 LTO，保持增量编译速度并减少跨 crate 内联

[profile.dev.package."*"]
opt-level = "z"      # 所有第三方依赖（HAL / Embassy / cortex-m 等）按最小体积优化

[profile.release]
debug = 2            # 同样保留符号以便 probe-rs / defmt 解析崩溃栈与日志，不增加烧录体积
opt-level = "z"      # 优先压缩 Flash 体积（若更看重算力/实时性可改用 2 或 3）
lto = true           # 开启全程序链接时优化（Fat LTO），进一步缩小固件体积
codegen-units = 1    # 单代码生成单元，最大化优化效果（编译稍慢，仅建议用于 release）
```

> **关于 `lto = true` 的注意**：请尽量不要在 `[profile.dev]` 中开启 `lto = true`。Fat LTO 会关闭 Cargo 增量编译、显著拖慢每次改代码后的重编速度，并把 `opt-level = "z"` 的依赖与你的业务代码跨 crate 深度内联在一起。

### 常见 Profile 参数说明与影响

| 参数 / 配置节 | 常见取值 | 作用说明 | 对固件体积与调试的实际影响 |
| :--- | :--- | :--- | :--- |
| **`opt-level`** | `0`（默认 dev）<br>`1`<br>`2` / `3`<br>`"s"` / `"z"` | 控制 LLVM 优化强度：<br>`0` 不优化；`1` 基础优化；`2`/`3` 面向速度优化；`"s"`/`"z"` 面向代码体积优化（`"z"` 更激进） | • `0`：单步最线性、变量完整，但 Flash 占用最大。<br>• `1`：折中档，减小明显体积的同时仍较易单步。<br>• `2`/`3`/`"s"`/`"z"`：大量函数内联与指令重排，单步可能跳跃、断点可能漂移、部分变量被优化掉。 |
| **`debug`** | `false` (`0`)<br>`"line-tables-only"`<br>`1` (`"limited"`)<br>`2` (`true` / `"full"`) | 控制写入 ELF 文件的 DWARF 调试信息详尽程度 | **DWARF 信息只保存在宿主机 `.elf` 中，不会烧录进芯片 Flash/RAM**。<br>嵌入式项目建议 `dev` 与 `release` 都保持 `debug = 2`，否则无法源码断点和查看变量，`defmt`/回溯也会受限。 |
| **`lto`** | `false`<br>`"thin"`<br>`true` (`"fat"`)<br>`"off"` | 链接时优化（Link-Time Optimization），跨 crate 合并优化与死代码消除 | • `false`：编译最快、跨 crate 调用边界清晰，适合 `dev`。<br>• `"thin"`：并行 LTO，体积与编译耗时折中。<br>• `true`（Fat LTO）：体积最小，但链接慢、内联重、禁用增量编译，适合 `release`。 |
| **`[profile.dev.package."*"]`** | `opt-level = "z"` 等 | Cargo **Profile Override** 语法：仅对所有外部依赖 crate 生效，不影响当前工作区成员自身代码 | 解决嵌入式最常见的“不开优化 Flash 装不下，开了优化自己代码没法单步”的矛盾；依赖体积小、业务代码依然逐行可调。 |
| **`codegen-units`** | `1` ~ `256` | 每个 crate 拆分并行代码生成的单元数 | 设为 `1` 可释放更多跨模块优化并进一步减小 Flash，但编译更慢；推荐仅在 `[profile.release]` 使用。 |
| **`incremental`** | `true` / `false` | 增量编译缓存 | `dev` 默认为 `true` 可加快二次编译；开启 `lto = true` 时 Cargo 会自动禁用增量编译。 |
| **`strip`** | `"none"`（默认）<br>`"debuginfo"` / `"symbols"` | 从编译产物中剥离调试信息或符号表 | **嵌入式调试切勿开启 `strip`**（不要设为 `true` / `"symbols"`），否则会清除 DWARF 与 RTT/`defmt` 符号表导致无法调试或解析日志。 |

### Embassy / 异步固件调试小贴士

- **入口断点位置**：`#[embassy_executor::main]` 宏本身只展开为一个 `noreturn` 包装函数去启动执行器，真正的业务代码在独立的异步状态机里。请直接把断点打在 `async fn main` **函数体内的业务语句**上并按 `F9` 运行到达。
- **跨 `.await` 单步**：遇到未就绪的 `.await` 时，异步任务会返回 `Poll::Pending` 将控制权交回执行器（进入 `wfe` 休眠）。跨 `.await` 调试请在 **`.await` 之后的下一行打断点按 `F9`**，或使用 **运行到光标处（`Alt+F9`）**。
- **硬件断点数量**：例如 Cortex-M0+（如 STM32G0）硬件仅有 4 个 FPB 断点槽位，步过/步出过程也会临时借用槽位；日常调试尽量只保留 1～2 个活动断点。

### 官方文档参考

更多完整参数（如 `panic`、`overflow-checks`、`split-debuginfo`、自定义 profile 继承 `inherits` 等），请参阅 Rust / Cargo 官方文档：

- Cargo Book — Profiles（完整参数手册）：<https://doc.rust-lang.org/cargo/reference/profiles.html>
- Cargo Book — Profile Overrides（按依赖覆写优化等级）：<https://doc.rust-lang.org/cargo/reference/profiles.html#overrides>
- The Embedded Rust Book：<https://docs.rust-embedded.org/book/>

---

## Prerequisites & Local Build

For hardware sessions, use `probe-rs >= 0.30`. If it is on your system `PATH`, check it with `probe-rs --version`. Alternatively, open `Settings | Tools | ChipProbe Debugger` to download an IDE-managed copy in one click or select a custom local executable.

To build the plugin, set `JAVA_HOME` to the JetBrains Runtime bundled with RustRover 2026.3. On Linux or macOS, run the Gradle wrapper from the repository root.

```sh
bash ./gradlew clean test buildPlugin -x buildSearchableOptions --console=plain
```

The installable archive is `build/distributions/chipprobe-debugger-0.4.0.zip`. On Windows, use the PowerShell commands below.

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
