# ChipProbe Debugger

[English](README.md) | **简体中文**

面向 **RustRover**（及兼容的 JetBrains IntelliJ 平台 IDE）的嵌入式 Rust 可视化硬件调试插件，底层基于 [`probe-rs`](https://probe.rs) CLI 与 DAP 调试服务器。

> *声明：本项目为独立社区插件，与 JetBrains 及 `probe-rs` 官方无隶属关系。*

---

## 实机运行截图（STM32F439ZI Nucleo）

### 1. 右侧 `ChipProbe` 目标浏览器与原生彩色控制台
| 右侧目标配置与探针树 | 原生 ANSI 彩色 `probe-rs run` 输出 |
| :---: | :---: |
| ![ChipProbe 侧边栏](docs/screenshots/01-chipprobe-sidebar.png) | ![彩色运行控制台](docs/screenshots/02-colored-run-console.png) |

### 2. 硬件断点、`RTT / defmt`、`Peripherals`（CMSIS-SVD）与 `Memory / Faults`
![断点、变量与 RTT](docs/screenshots/03-breakpoints-variables-rtt.png)

![外设寄存器、SRAM 内存、反汇编与 Cortex-M 故障诊断](docs/screenshots/04-peripherals-memory-faults.png)

---

## 核心特性概览

- **Cargo 工作区发现与单向配置同步**：自动扫描工作区各成员包的嵌入式固件入口，单向读取 `.cargo/config.toml` 的 `probe-rs` runner 与 `Embed.toml` 配置（绝不回写项目文件），并在右侧 **ChipProbe** 侧边栏与主工具栏保持同步。
- **内置芯片检索 + 自定义目标芯片**：内置 4,300+ 款 `probe-rs` 芯片的实时搜索下拉框；针对非内置 MCU，提供**自定义目标中心**，支持已有 YAML 集合、ARM CMSIS-Pack（`.pack`）转换及 Keil `.FLM` 算法合成完整 YAML。
- **自定义 `.bin` 与 TOML 清单烧录**：支持单文件快速烧录（`.bin` / `.hex` / `.elf` / `.uf2`，手动指定基地址与 `--skip`）和 `chipprobe-flash.toml` 声明式多段顺序烧录（适配 Bootloader + 打包 App + 测试预置数据 `.bin`），默认保留同扇区未写字节（`--restore-unwritten`），并支持 `.bin` 只读回读校验。
- **原生 `XDebugger` 可视化调试**：全面兼容 2026.3+ Split Debugger，支持硬件断点、DWT 数据观察点、LTO 内联快速步过、多核调用栈、Cortex-M 异常捕获，以及 **`RTT / defmt`**、**`Peripherals`（CMSIS-SVD）**、**`Memory & Faults`** 三大嵌入式视图。
- **工程环境变量共享与受管工具链**：统一管理 `.env` 与手动变量并同步到 IDE 终端、Cargo 运行配置及 Rust 工具链；支持一键下载 IDE 受管 `probe-rs` 与中/英文界面实时切换。

---

## 专题文档导航

| 文档 | 内容说明 |
| :--- | :--- |
| [快速上手与运行配置](docs/zh-CN/getting-started.md) | 前置环境、侧边栏浏览器、`.cargo/config.toml` 单向同步、Run / Debug / Attach / 查看日志及硬件工具总览 |
| [自定义镜像与清单烧录（`.bin` / TOML）](docs/zh-CN/custom-flash-images.md) | 烧录原始 `.bin` / `.hex` / `.elf` / `.uf2`、`chipprobe-flash.toml` 语法规范、相对路径解析、防呆保护与 `.bin` 校验 |
| [自定义目标芯片（YAML / `.pack` / `.FLM`）](docs/zh-CN/custom-targets.md) | 使用 `--chip-description-path` 支持非内置芯片，以及通过 `target-gen` 导入 CMSIS-Pack 与 `.FLM` |
| [调试技巧、单步体验与 Cargo 编译配置](docs/zh-CN/debugging-and-profiles.md) | 推荐 `Cargo.toml` Profile 配置、内联单步、Embassy 异步调试贴士、RTT/defmt、SVD 外设与故障诊断 |
| [工程环境变量与 `probe-rs` 工具链](docs/zh-CN/environment-and-toolchain.md) | IDE 受管 `probe-rs` 下载、`.env` 优先级、终端与 Rust 工具同步、插件语言切换 |

版本更新记录见 [CHANGELOG.md](CHANGELOG.md)，模块架构说明见 [ARCHITECTURE.md](ARCHITECTURE.md)。

---

## 环境要求与本地构建

硬件调试需安装 `probe-rs >= 0.30`（可在终端执行 `probe-rs --version` 验证），或直接打开 **Settings | Tools | ChipProbe Debugger** 一键下载 IDE 受管版本。

从源码构建时，请将 `JAVA_HOME` 指向 RustRover 2026.3+ 自带的 JetBrains Runtime：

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

构建生成的可安装插件包位于 `build/distributions/` 目录。

## 致谢

本插件由作者与 **Antigravity**、**Codex** 协作开发。

## 开源协议

本项目采用双协议授权，你可以任选其一使用：

- **Apache License 2.0**（[LICENSE-APACHE](LICENSE-APACHE) 或 <http://www.apache.org/licenses/LICENSE-2.0>）
- **MIT License**（[LICENSE-MIT](LICENSE-MIT) 或 <http://opensource.org/licenses/MIT>）
