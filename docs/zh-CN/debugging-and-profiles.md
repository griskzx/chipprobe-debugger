# 调试技巧、单步体验与 Cargo 编译配置

[返回中文首页](../../README.zh-CN.md) | [English](../en/debugging-and-profiles.md)

## 可视化调试能力

ChipProbe 深度集成 JetBrains 原生 `XDebugger`（兼容 2026.3+ Split Debugger 架构）：

- **断点与观察点**：编辑器行号红点硬件断点、函数符号断点与 DWT 数据观察点（读取 / 写入 / 读写）。
- **智能单步体验**：
  - 内置轻量 DWARF v2–v5 与 ARM/Thumb-2 控制流出口分析，**步过（F8）** 可单步越过高度内联的 HAL/依赖库函数。
  - 支持虚拟内联 **步入（F7）**、语句级 **强制步入（`Alt+Shift+F7`）** 以及反汇编视图中的 **汇编指令单步（Step Instruction）**。
  - 默认启用仅项目代码步进（Just My Code）：**步过（F8）**与**步入（F7）**均自动跳过第三方库与 Rust 标准库；如需进入库源码可在 **Settings | Tools | ChipProbe Debugger** 勾选 **允许步入第三方库与 Rust 标准库**（暂停后仍可在调用栈点击查看库帧，并兼容 RustRover 原生 **隐藏库调用帧** 按钮）。
- **异常捕获**：可在运行配置中独立勾选捕获 Cortex-M `HardFault` 与 `Reset`，在异常入口自动暂停。
- **三大嵌入式专属视图**：
  - **`RTT / defmt`**：多通道日志、级别过滤、关键词搜索、源码 `file:line` 点击跳转与下行指令输入。
  - **`Peripherals`**：高亮单步变化的核心寄存器，提供 CMSIS-SVD 位域树、枚举解码、读改写与 `readAction` 副作用保护。
  - **`Memory & Faults`**：Hex + ASCII 内存读写、500 ms 不停机 Live Watch、当前 `PC` 附近 ARM/RISC-V 反汇编及 Cortex-M `CFSR` / `HFSR` / `MMFAR` / `BFAR` 一键解码。

> **关于为何源码调试必须指向 `.elf`**：原始 `.bin` 与 Intel `.hex` 文件只包含待烧写字节（`.hex` 额外包含地址），不包含 DWARF 源码符号表。源码级 Debug 请始终指向编译阶段产出的 `.elf`；需要烧录或校验 `.bin` / `.hex` 成品包与测试夹具时，请使用 [自定义镜像烧录工具](custom-flash-images.md)。

---

## Cargo 编译配置建议（Profile & 优化等级）

在嵌入式 Rust 中，`Cargo.toml` 里的 `[profile.*]` 会直接决定 **Flash 体积、单步调试线性度、断点命中率以及变量可见性**。如果在 `[profile.dev]` 中开启高优化（如 `opt-level = "z"` + `lto = true`），编译器会进行跨 crate 内联与指令重排，导致单步光标跳跃或局部变量显示 `<optimized out>`。

### 推荐 `Cargo.toml` 配置

兼顾 **小容量 MCU Flash（如 64–128 KiB）** 与 **流畅单步调试** 的实用配置：第三方依赖按体积压缩，自己的业务 crate 保持不优化并关闭 `dev` 阶段 LTO：

```toml
[profile.dev]
debug = 2            # 保留完整 DWARF 调试符号（仅存在宿主机 ELF 中，不占芯片 Flash/RAM）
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

> **注意**：尽量不要在 `[profile.dev]` 中开启 `lto = true`。Fat LTO 会关闭 Cargo 增量编译、显著拖慢二次编译速度，并将 `opt-level = "z"` 的外部依赖与你的业务代码深度内联在一起。

### 常见 Profile 参数对照表

| 参数 / 配置节 | 常见取值 | 对固件体积与调试的实际影响 |
| :--- | :--- | :--- |
| **`opt-level`** | `0`、`1`、`2` / `3`、`"s"` / `"z"` | `0` 单步最线性、变量完整，但 Flash 占用最大；`1` 为平衡折中；`2`/`3`/`"s"`/`"z"` 会引入大量内联与指令重排，部分变量可能显示 `<optimized out>`。 |
| **`debug`** | `false` (`0`)、`"line-tables-only"`、`1`、`2` (`true`) | **DWARF 信息只保存在宿主机 `.elf` 中，不会烧录进芯片 Flash/RAM。** 建议 `dev` 与 `release` 都保持 `debug = 2`。 |
| **`lto`** | `false`、`"thin"`、`true` (`"fat"`) | `dev` 推荐 `false` 保持增量编译与清晰调用边界；`release` 推荐 `"thin"` 或 `true`。 |
| **`[profile.dev.package."*"]`** | `opt-level = "z"` | 仅压缩所有第三方依赖 crate，不影响当前工作区自身代码，完美兼顾体积与调试体验。 |
| **`codegen-units`** | `1` ~ `256` | 设为 `1` 可进一步减小 Flash 体积但编译较慢，建议仅用于 `[profile.release]`。 |
| **`strip`** | `"none"`（默认） | **嵌入式调试切勿开启 `strip`**，否则会清除 DWARF 与 RTT/`defmt` 符号表导致无法调试或解析日志。 |

---

## Embassy / 异步固件调试小贴士

- **入口断点位置**：`#[embassy_executor::main]` 宏展开为一个 `noreturn` 包装函数用于启动执行器，真正业务代码在异步状态机内。请把断点打在 `async fn main` **函数体内的业务语句**上并按 `F9` 继续。
- **跨 `.await` 单步**：当 `.await` 返回 `Poll::Pending` 时，任务会交回执行器进入 `wfe` 休眠。请在 **`.await` 之后的下一行打断点按 `F9`**，或使用 **运行到光标处（`Alt+F9`）**。
- **硬件断点数量限制**：Cortex-M0+（如 STM32G0）通常仅有 4 个 FPB 硬件断点槽位，且步过/步出过程会临时借用槽位；日常调试建议只保留 1～2 个活动断点。

### 官方文档参考

- Cargo Book — Profiles：<https://doc.rust-lang.org/cargo/reference/profiles.html>
- Cargo Book — Profile Overrides：<https://doc.rust-lang.org/cargo/reference/profiles.html#overrides>
- The Embedded Rust Book：<https://docs.rust-embedded.org/book/>
