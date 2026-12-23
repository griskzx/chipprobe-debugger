# Custom Target Chips (YAML / CMSIS-Pack / `.FLM`)

[Back to README](../../README.md) | [简体中文](../zh-CN/custom-targets.md)

`probe-rs` ships with 4,300+ built-in chips, but newer, niche, or vendor-specific MCUs often require an external `probe-rs` chip description YAML (`--chip-description-path`). ChipProbe provides a dedicated **Custom Target Hub** to manage, reuse, and generate these target definitions.

---

## Opening the Custom Target Hub

1. Open a ChipProbe Run/Debug Configuration.
2. Next to the **Target chip** selector, click **Custom…** (or **Targets…** when a custom YAML is already active).

Once applied, ChipProbe automatically passes `--chip-description-path` across **Run**, **Debug (DAP)**, **Flash**, **Verify**, **Erase**, **Readback**, **Firmware Size**, and **MCU Connection Diagnostics**, and pins the custom YAML variants at the top of the chip search dropdown.

---

## Tab 1: YAML & Collection

Use this tab when you already have a `probe-rs` target YAML file (for example, `device/MY_MCU.yaml`):

- Click **Browse YAML…** to load any `.yaml` / `.yml` file directly, or select a previously saved target from your **Project** (`.idea/chipprobe/targets`) or **Global** collection.
- Inspect the parsed chip **variants**, **cores**, **Flash (`!Nvm`)**, **RAM (`!Ram` / writable `!Generic`)**, and **flash algorithms** before applying.
- Warnings highlight incomplete definitions (such as missing RAM or flash algorithm instructions) without blocking attach-only or RAM-debug workflows.

---

## Tab 2: Import ARM CMSIS-Pack (`.pack`)

Convert a vendor ARM CMSIS-Pack archive (`.pack`) or extracted pack folder into `probe-rs` YAML files using `target-gen pack`:

1. Ensure `target-gen` is installed (the dialog detects it automatically or offers a 1-click **Install target-gen** button running `cargo install probe-rs-target-gen`).
2. Choose the `.pack` file or unzipped pack directory.
3. Choose where to save the generated YAML:
   - **Project** (`.idea/chipprobe/targets`)
   - **Global** (shared across all projects)
   - **Custom folder…**
4. Click **Generate YAML**. ChipProbe runs `target-gen pack`, detects the newly generated YAML file(s), and automatically switches to **YAML & Collection** with the generated chip ready to select.

---

## Tab 3: Generate from Standalone `.FLM`

If your chip vendor only provides a Keil/CMSIS `.FLM` flash algorithm ELF (without a full `.pack` descriptor):

1. Select the `.FLM` (or flash-algorithm ELF) file and click **Read Algo**.
2. ChipProbe invokes `target-gen elf` to extract the flash algorithm block and auto-fills Flash start address and size.
3. Enter the **Chip name**, **Core architecture** (e.g., `ARMv6-M`, `ARMv7-M`, `ARMv7E-M`, `ARMv8-M`, `RISC-V`), and **RAM start + size** (required by the on-chip flash loader).
4. Click **Generate YAML** to synthesize a complete, `probe-rs`-compatible `ChipFamily` YAML file and jump directly to **YAML & Collection**.

---

## Compatibility Notes

- Supports both standard indented YAML and zero-indent `serde_yaml` / `target-gen` sequence output (`variants:` / `memory_map:` / `flash_algorithms:`), as well as writable `!Generic` RAM regions (such as `IRAM2` / `CCMRAM` / `DTCM`).
- To stop using a custom YAML and return to the built-in `probe-rs` chip catalog, click **Clear** on the custom target banner next to **Target chip**.
