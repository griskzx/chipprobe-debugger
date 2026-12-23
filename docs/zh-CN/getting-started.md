# 快速上手与运行配置

[返回中文首页](../../README.zh-CN.md) | [English](../en/getting-started.md)

## 前置要求

- **RustRover 2026.3+**（或兼容的 JetBrains IntelliJ 平台 2026.3+ IDE 并启用 Rust 插件）。
- **`probe-rs >= 0.30`**：可在系统 `PATH` 中安装（`probe-rs --version` 验证），或直接在 **Settings | Tools | ChipProbe Debugger** 中一键下载 IDE 受管版本。

---

## Cargo 工作区自动发现与单向同步

打开嵌入式 Rust 工程后：

1. ChipProbe 通过 `cargo metadata`（附 TOML 回退）扫描工作区全部成员包，自动继承上层 `.cargo/config.toml` 和 `Embed.toml` 配置。
2. 首次打开工程会自动导入识别到的嵌入式二进制目标；后续新增的二进制可通过侧边栏工具栏的 **导入 Cargo 目标…** 随时补导。
3. **单向同步 `.cargo/config.toml` runner**：当 `.cargo/config.toml` 配置了 `runner = "probe-rs run --chip ..."` 时，插件会自动将其中的芯片、协议、速率、自定义 `--chip-description-path`、擦除校验选项和附加参数单向同步至运行配置，**绝不修改项目源码或 `config.toml`**；你在 IDE 界面中的手动修改也会被保留。
4. 在运行/调试配置中展开 **高级 probe-rs 选项**，可直接编辑完整 `probe-rs 参数` 框，并与界面控件双向同步。

---

## 右侧 `ChipProbe` 浏览器

打开 IDE 右侧的 **ChipProbe** 工具窗口，包含两大分组：

- **调试探针**：显示所有在线 USB 探针（ST-Link、J-Link、CMSIS-DAP、ESP USB-JTAG 等）。点击或右键 **固定探针** 可将其设为整个工程的默认探针，所有预设同步生效；连接多个探针且未指定时，启动前会弹出探针选择器避免命令行卡死。
- **固件配置**：与主工具栏实时联动的运行配置列表，支持复制配置以并存不同 `--features` 或内存布局变体。

### 固件常用操作

| 操作 | 行为说明 |
| :--- | :--- |
| **构建（Build）** | 按主工具栏选中的 profile（`dev`、`release` 或自定义 profile）调用 Cargo 构建，输出彩色诊断到 **Build** 窗口，并在完成后报告基于链接脚本的 ELF Flash / RAM 占用表。 |
| **运行（Run）** | 构建（若启用）、按配置烧录并通过 `probe-rs run` 输出彩色 RTT/defmt 日志。 |
| **调试（Debug）** | 智能调试：默认开启 `--preverify`，芯片内容与当前 ELF 一致时自动跳过重烧，直接复位启动完整 DAP 可视化调试。 |
| **附加运行中的芯片（不复位）**（右键菜单） | 不编译、不烧录、不复位，直接附着正在运行的 MCU 进行在线调试。 |
| **查看日志（不烧录）** | 执行 `probe-rs attach`，不编译、不擦写、不复位，直接实时查看 RTT/defmt 日志。 |
| **下载到 Flash** | 仅通过 `probe-rs download` 烧录编译产物，不进入调试会话。 |
| **固件 Flash 与 RAM 占用** | 结合芯片存储映射与链接脚本（`memory.x`、`flip-link` 等）展示段占用统计。 |

### 硬件工具菜单

点击侧边栏工具栏的 **硬件工具** 下拉图标（或在侧边栏空白处右键）：

- **复位目标芯片**（`probe-rs reset`）
- **烧录自定义镜像（`.bin` / TOML）…** — 烧录独立 `.bin` / `.hex` / `.elf` / `.uf2` 或 `chipprobe-flash.toml` 多段清单（[详见专题文档](custom-flash-images.md)）
- **擦除、回读或校验 Flash…** — 全片擦除、半片擦除、指定区间擦除（保留未触及字节）、Flash 回读备份及只读 `probe-rs verify`
- **检查目标芯片连接** — 两阶段硬件嗅探（`probe-rs info --verbose` 总线枚举 + 32 位 `probe-rs read` 握手）
- **探针与 SWD 诊断** — 输出完整底层总线拓扑与诊断日志
