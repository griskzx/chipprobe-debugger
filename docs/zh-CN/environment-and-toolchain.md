# 工程环境变量、`probe-rs` 工具链与插件设置

[返回中文首页](../../README.zh-CN.md) | [English](../en/environment-and-toolchain.md)

在 **Settings | Tools | ChipProbe Debugger** 中可集中管理 `probe-rs` 工具链、工程环境变量、单步过滤及插件界面语言。

---

## `probe-rs` 工具链管理

提供三种工作模式：

1. **自动检测 / IDE 受管**（默认）：优先使用 IDE 受管目录中的 `probe-rs`，未安装时自动查找系统 `PATH`。
2. **使用 IDE 下载的 `probe-rs`**：点击一键下载按钮，自动拉取官方 GitHub Release 归档并校验 SHA-256，不污染全局 Cargo 环境。
3. **自定义独立安装路径**：手动指向本机任意 `probe-rs` 可执行文件。

设置页还提供一键复制当前解析到的 `probe-rs` 路径，方便在终端或脚本中复用。

---

## 工程环境变量同步（`.env`）

ChipProbe 自动监听项目 `.env` 文件（以及你在设置中额外指定的 `.env` 文件），并按以下优先级合并生效：

```text
ChipProbe 设置中手动输入的变量  >  项目 .env 文件  >  IDE 与系统原有环境
```

保存设置或 `.env` 文件变更时，变量会自动同步到：

- ChipProbe 自身的构建、运行、调试与 Flash 工具
- 新打开的 IDE 终端标签页
- 官方 Cargo 运行配置（官方 Cargo 配置中显式填写的同名变量始终保持最高优先级）
- RustRover 的 Cargo 构建、External Linters 与 Rustfmt 工具链

### 在已打开的终端中刷新变量

新开终端标签页会自动生效；若想在已打开的 POSIX 终端（Git Bash / bash / zsh）中加载最新变量，可在工程根目录执行：

```sh
. ./.idea/chipprobe/chipprobe-env.sh
```

---

## 单步过滤与界面语言

- **允许步入第三方库与 Rust 标准库**：默认不勾选（Just My Code 模式），**步过（`F8`）**与**步入（`F7`）**均只停留在当前项目代码中，直接跳过第三方依赖与 `core`/`std` 只看结果；需要单次深入库代码时可使用 **强制步入（`Alt+Shift+F7`）**，或勾选此项全局允许。无论是否勾选，暂停或发生 HardFault / Panic 时仍可在 **Frames 调用栈**中点击查看库源码。
- **插件语言**：支持 **跟随 IDE**、**English**、**简体中文** 三选一；应用后右侧栏与菜单文案立即切换。
