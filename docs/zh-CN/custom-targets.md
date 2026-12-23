# 自定义目标芯片（YAML / CMSIS-Pack / `.FLM`）

[返回中文首页](../../README.zh-CN.md) | [English](../en/custom-targets.md)

`probe-rs` 内置了 4,300+ 款芯片，但较新的国产/小众或厂商定制 MCU 往往需要外部芯片描述 YAML（`--chip-description-path`）。ChipProbe 提供专门的 **自定义目标中心**，用于统一管理、复用和生成此类芯片描述文件。

---

## 打开入口

1. 打开任意 ChipProbe 运行/调试配置；
2. 在 **目标芯片** 选择框右侧点击 **自定义目标…**（已激活自定义 YAML 时显示 **集合/导入…**）。

应用后，ChipProbe 会在 **运行**、**调试（DAP）**、**下载烧录**、**自定义镜像烧录**、**擦除 / 回读 / 校验**、**固件体积分析** 及 **连接诊断** 中自动透传 `--chip-description-path`，并将自定义 YAML 中的型号置顶显示在芯片搜索下拉列表中。

---

## 页签一：已有 YAML 与集合

适合已有现成 `probe-rs` YAML 文件（如 `device/THD89-E512.yaml`）的场景：

- 点击 **浏览 YAML…** 直接选取本地 `.yaml` / `.yml` 文件，或从已保存的 **工程集合**（`.idea/chipprobe/targets`）和 **全局集合** 中点选复用；
- 选择后立即展示解析出的芯片 **型号列表**、**内核架构**、**Flash（`!Nvm`）**、**RAM（`!Ram` 及可写 `!Generic`）** 和 **烧录算法数**；
- 若 YAML 缺少 RAM 或烧录算法指令，会给出清晰的非阻断警告提示（不阻碍纯 Attach 或 RAM 调试）。

---

## 页签二：导入 ARM CMSIS-Pack（`.pack`）

借助 `target-gen pack` 直接将厂商提供的 `.pack` 压缩包或已解压目录转换为 `probe-rs` YAML：

1. 确认已安装 `target-gen`（弹窗自动检测；若缺失可一键点击 **一键安装 target-gen** 执行 `cargo install probe-rs-target-gen`）；
2. 选择 `.pack` 文件或解压后的 Pack 目录；
3. 选择 YAML 保存位置：
   - **当前工程**（`.idea/chipprobe/targets`）
   - **全局目录**（跨项目共享）
   - **自定义目录…**
4. 点击 **生成 YAML**，转换完成后自动定位新生成的 YAML 文件并切回 **已有 YAML 与集合** 供直接选用。

---

## 页签三：从单个 `.FLM` 生成

当芯片厂商只提供 Keil / CMSIS `.FLM` 烧录算法文件（无完整 `.pack` 包）时：

1. 选择 `.FLM`（或 Flash 算法 ELF）文件并点击 **读取算法**；
2. 插件调用 `target-gen elf` 提取烧录算法并自动识别 Flash 起始地址与容量；
3. 补填 **芯片型号名**、**内核架构**（如 `ARMv6-M` / `ARMv7-M` / `ARMv7E-M` / `ARMv8-M` / `RISC-V`）以及 **RAM 起始地址与大小**（Flash 烧录算法加载到 RAM 执行必需）；
4. 点击 **生成 YAML** 自动合成符合 `probe-rs` 规范的完整 `ChipFamily` YAML 文件。

---

## 兼容性说明

- 同时兼容标准缩进 YAML 和 `serde_yaml` / `target-gen` 输出的零缩进列表写法，并支持识别可写 `!Generic` 内存段（如 `IRAM2`、`CCMRAM`、`DTCM`）。
- 如需切回 `probe-rs` 内置芯片库，点击芯片框下方自定义 YAML 提示条右侧的 **清除** 即可。
