# 自定义镜像与清单烧录（`.bin` / TOML）

[返回中文首页](../../README.zh-CN.md) | [English](../en/custom-flash-images.md)

在嵌入式工程里，**编译/打包阶段** 与 **烧录/调试阶段** 职责清晰分离：

- **源码级 Debug**：始终依赖编译阶段生成的 **`.elf`** 文件（仅 `.elf` 包含 DWARF 调试符号；`.bin` 和 `.hex` 都不包含源码符号信息）。
- **自定义镜像烧录与校验**：直接消费任意 `.bin`、Intel `.hex`、`.elf` 或 `.uf2` 文件——非常适合以下常见需求：
  - Boot + App 架构中由脚本拼装了自定义头、版本号、CRC 或签名的成品 `.bin`；
  - 测试阶段预先写好的 Flash 状态/NVS 配置/校准参数 `.bin`（直接烧到指定地址以跳过耗时初始化流程）；
  - 字库、资源表、证书或第三方预编译固件分区。

---

## 如何打开

通过以下任一入口即可打开 **Flash 烧录、擦除、回读与校验** 弹窗（**未连接 USB 探针时也可离线打开**，方便先查询芯片 Flash 布局、生成清单模板或核验基地址，真正点击「执行操作」时再检查并选择探针）：

1. 右侧 **ChipProbe** 工具栏 → **硬件工具**（探针下拉图标）→ **烧录自定义镜像 (`.bin` / TOML)…**
2. 任意 ChipProbe 运行/调试配置 → **Flash 工具…** → **烧录镜像** 页签。

---

## 模式一：单文件快速烧录

适合临时烧录单个 `.bin` / `.hex` / `.elf` / `.uf2` 文件：

1. 选择 **单文件快速烧录 (`.bin` / `.hex` / `.elf` / `.uf2`)**。
2. 选择 **镜像文件**。
3. **格式** 默认为 **自动识别（按后缀）**（`.bin` → `bin`，`.hex`/`.ihex` → `hex`，`.uf2` → `uf2`，其余走 ELF/目标默认）。
4. 当识别为 **原始二进制 (`.bin`)** 时，**基地址** 和 **跳过字节** 自动启用：
   - **基地址**：加载芯片 Flash 布局后会自动填入主 Flash 起始地址（兼容内置芯片与自定义 `--chip-description-path` YAML，如 STM32 为 `0x08000000`、THD89 为 `0x0C000000`），可随时手动修改。
   - **跳过字节（`--skip`）**：可选，跳过 `.bin` 文件开头指定字节数（默认 `0`，支持十进制或 `0x100` 十六进制）。
5. 输入框下方会实时显示有效大小、写入区间 `[起始..结束)`，以及该区间是否位于芯片已知 NVM 范围内。

---

## 模式二：清单批量烧录（`chipprobe-flash.toml`）

适合需要按固定顺序烧录 2～3 个及以上镜像（如 Bootloader + 打包 App + 测试预置 `.bin`），并希望纳入 Git 团队共享或由构建脚本生成的项目。

### 自动探测与一键生成模板

打开弹窗时，插件会自动在当前工作目录（及工程根目录）查找以下默认清单文件：

- `chipprobe-flash.toml`
- `flash.toml`
- `.chipprobe/flash.toml`

如果项目尚未建立清单，点击 **新建模板…** 即可根据当前芯片的主 Flash 起始地址生成一份带注释的 `chipprobe-flash.toml`。

### 路径解析规则（相对路径优先）

清单中每条 `path` 按以下优先级解析：

1. **相对路径** 优先相对于 **清单文件所在目录** 解析；
2. 若清单目录下不存在，再回退到当前工作目录查找；
3. **绝对路径** 直接使用。

同时支持正斜杠（`"firmware/boot.bin"`）和 TOML 单引号原样 Windows 路径（`'firmware\boot.bin'`）。

### `chipprobe-flash.toml` 示例

```toml
# ChipProbe Debugger 烧录清单
# 相对路径优先按本清单文件所在目录解析，也支持绝对路径。

chip = "STM32F439ZI"       # 可选：当弹窗中芯片型号留空时作为默认填充
reset_after = true         # 全部勾选镜像烧录完成后，在最后一步复位一次芯片
restore_unwritten = true   # 保留共享扇区中未被覆写的字节（推荐开启）
verify = true              # 每步烧录后回读校验
# preverify = false        # 开启后跳过与片上 Flash 内容一致的镜像
# chip_erase = false       # 开启后仅在首条启用镜像执行 --chip-erase

[[image]]
name = "Bootloader"
path = "firmware/bootloader.bin"
address = 0x0800_0000      # 支持十六进制字面量、字符串 "0x08000000" 或十进制
max_size = "64KiB"         # 可选：分区上限保护，文件超长直接拦截防覆盖后续分区
enabled = true

[[image]]
name = "App (Packed)"
path = "target/app_packed.bin"
range = "0x08010000..0x08050000"  # 简写：同时设置起始地址与分区上限
# skip = 0                 # 可选：跳过 .bin 开头字节数

[[image]]
name = "Test NVS Fixture"
path = "fixtures/nv_preset.bin"
address = "0x08060000"
max_size = "16KiB"
enabled = false            # 默认不勾选；可在弹窗表格中随时临时勾选启用
```

### 字段完整说明

#### 顶层可选默认参数

| 字段 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `chip` | 字符串 | — | 可选目标芯片提示（仅当弹窗芯片框为空时填入） |
| `restore_unwritten` | 布尔 | `true` | 传递 `--restore-unwritten`，确保烧录小块 `.bin` 不会擦坏同一 Flash 扇区里的相邻数据 |
| `chip_erase` | 布尔 | `false` | 开启全片擦除时，**仅对第一条启用镜像传递 `--chip-erase`**，后续镜像自动切为 `--restore-unwritten` |
| `verify` | 布尔 | `true` | 每步烧录后追加 `--verify` 回读比对 |
| `preverify` | 布尔 | `false` | 烧录前追加 `--preverify`，内容一致则跳过写入 |
| `reset_after` | 布尔 | `true` | **仅对最后一条启用镜像传递 `--reset`**，避免中途提前复位 |
| `allow_erase_all` | 布尔 | `false` | 追加 `--allow-erase-all`（允许擦除受保护区域，慎用） |

#### 镜像条目（`[[image]]` 或 `[[images]]`）

| 字段 | 是否必填 | 说明 |
| :--- | :--- | :--- |
| `path`（别名：`file`） | 是 | 镜像文件路径（支持 `.bin` / `.hex` / `.elf` / `.uf2`，相对路径优先相对于清单目录） |
| `name`（别名：`label`） | 否 | 弹窗表格和运行控制台中的显示名称（默认取文件名） |
| `format`（别名：`binary_format`） | 否 | `"auto"`（默认）、`"bin"`、`"hex"`、`"elf"` 或 `"uf2"` |
| `address`（别名：`base_address`、`start`、`start_address`） | `.bin` 必填 | 目标 Flash 基地址（如 `0x08000000`、`0x0800_0000`、`"0x08000000"`） |
| `max_size`（别名：`size`） | 否 | 允许写入的最大字节上限（如 `"64KiB"`、`0x10000`、`65536`），超限拦截 |
| `end_address`（别名：`end`） | 否 | 分区结束地址（开区间，等价于 `max_size = end_address - address`） |
| `range` | 否 | 简写区间 `"0x08000000..0x08010000"` 或闭区间 `"0x08000000..=0x0800FFFF"`，一步设置地址与上限 |
| `skip`（别名：`skip_bytes`） | 否 | `.bin` 文件开头跳过的字节数（`--skip`，默认 `0`） |
| `enabled` | 否 | 弹窗预览表中的默认勾选状态（默认 `true`），可在 UI 中临时勾选或取消 |

---

## 安全防呆与顺序执行机制

- **默认保护同扇区相邻数据**：擦除策略默认为 **保留扇区内未写字节（`--restore-unwritten`）**。对于大扇区 MCU（如 STM32F4 单个 128 KiB 扇区），烧写一个 4 KiB 的配置 `.bin` 不会把同扇区其余字节擦空。
- **多段顺序执行保护**：
  - 同一份清单的多个启用项在**同一个运行标签页**按 `[1/N]`、`[2/N]` 顺序执行，任一步骤失败立即中止后续步骤。
  - 若选中了**全片擦除**，只会在第 1 步执行 `--chip-erase`，第 2 步起自动使用 `--restore-unwritten`，防止后段擦掉前段。
  - 若勾选了**烧录完成后复位芯片**，只会在最后一步执行 `--reset`。
- **执行前校验**：
  - **强拦截错误**：文件缺失或为空、`.bin` 未填基地址、`skip` 大于等于文件大小、有效长度超过 `max_size`/`end_address`、多个启用 `.bin` 目标区间重叠。
  - **非阻断确认提示**：`.bin` 地址超出芯片已知 NVM 范围时给出橙色提示，并在点击执行时二次确认（方便外部 QSPI 或自定义存储区场景）。

---

## 只读校验 `.bin` 镜像

在同一个弹窗中切换到 **校验 Flash** 页签，即可在不擦写芯片的前提下比对片上内容：

- 选择 `.bin` 文件（或将 **格式** 设为 **原始二进制 (`.bin`)**）后，**基地址** 和 **跳过字节** 自动启用；
- 插件会执行 `probe-rs verify --binary-format bin --base-address <ADDR> [--skip <N>] <PATH>`，同样自动携带自定义芯片 YAML（`--chip-description-path`）。
