# Custom Binary & Manifest Flashing (`.bin` / TOML)

[Back to README](../../README.md) | [简体中文](../zh-CN/custom-flash-images.md)

ChipProbe separates **firmware building/packaging** from **flashing and debugging**:

- **Source-level Debugging** always uses an **ELF** file (containing DWARF debug symbols) produced during compilation.
- **Custom Image Flashing & Verification** consumes any raw `.bin`, Intel `.hex`, `.elf`, or `.uf2` output — including script-packed firmware (with custom headers/CRCs/signatures), separate Bootloaders, pre-populated NVS/calibration test fixtures, or static asset partitions.

---

## Opening the Flash Image Tool

You can open the Flash Management dialog from either location (even **before connecting a USB probe**, so you can inspect the chip Flash map, generate a manifest template, or validate addresses offline):

1. Right sidebar **ChipProbe** → **Hardware Tools** (probe dropdown icon) → **Flash Custom Image (`.bin` / TOML)…**
2. Inside any ChipProbe Run/Debug Configuration → **Flash tools…** → **Flash image** tab.

When you click **Execute**, ChipProbe runs the debug-probe guard (auto-selecting a single probe, prompting if multiple probes are attached, or honoring your pinned project default probe) and streams colored `probe-rs` progress to the Run tool window.

---

## Mode 1: Single Image Quick Flash

Best for flashing a single `.bin`, `.hex`, `.elf`, or `.uf2` file on the fly:

1. Select **Single image (`.bin` / `.hex` / `.elf` / `.uf2`)**.
2. Choose the **Image file**.
3. **Format** defaults to **Auto (by extension)** (`.bin` → `bin`, `.hex`/`.ihex` → `hex`, `.uf2` → `uf2`, others → ELF/target default).
4. When the effective format is **Raw binary (`.bin`)**, **Base address** and **Skip bytes** activate automatically:
   - **Base address**: Automatically pre-filled with the target chip's primary Flash origin (including custom `--chip-description-path` YAML targets), and freely editable (e.g., `0x08010000`, `0x0C060000`).
   - **Skip bytes** (`--skip`): Optional leading byte count to skip at the start of the `.bin` file (default `0`; accepts decimal or hex like `0x100`).
5. Review the live range summary below the inputs (payload size, `[start..end)` address range, and whether it falls within known chip NVM regions).

---

## Mode 2: Multi-Image Flash Manifest (`chipprobe-flash.toml`)

Best for reproducible multi-partition setups (such as Bootloader + packed App + optional test fixture `.bin`) that you want to version-control in Git and share across your team or generate from build scripts.

### Auto-Discovery & Starter Template

When the Flash Management dialog opens, ChipProbe checks the active working directory (and project root) for any of these files:

- `chipprobe-flash.toml`
- `flash.toml`
- `.chipprobe/flash.toml`

If none exists, click **New template…** to generate a ready-to-edit `chipprobe-flash.toml` pre-populated with your chip's primary Flash base address.

### Relative-Path-First Resolution

For every `path` entry inside a manifest:

1. **Relative paths** resolve against the **manifest file's directory first**.
2. If not found there, ChipProbe falls back to the active working directory.
3. **Absolute paths** are used directly.

Both forward slashes (`firmware/boot.bin`) and TOML literal Windows paths (`'firmware\boot.bin'`) are supported.

### Example `chipprobe-flash.toml`

```toml
# ChipProbe Debugger Flash Manifest
# Relative paths resolve against this manifest file's directory first.

chip = "STM32F439ZI"       # Optional: used if target chip field is blank
reset_after = true         # Reset MCU once after the final enabled image
restore_unwritten = true   # Preserve untouched bytes in shared Flash sectors
verify = true              # Read back and verify each flashed image
# preverify = false        # Skip flashing regions already matching on-chip Flash
# chip_erase = false       # If true, applies --chip-erase ONLY to the 1st enabled image

[[image]]
name = "Bootloader"
path = "firmware/bootloader.bin"
address = 0x0800_0000      # Hex literal, quoted "0x08000000", or decimal
max_size = "64KiB"         # Optional partition ceiling; blocks flash if exceeded
enabled = true

[[image]]
name = "App (Packed)"
path = "target/app_packed.bin"
range = "0x08010000..0x08050000"  # Shorthand for address + max_size
# skip = 0                 # Optional bytes to skip at start of .bin

[[image]]
name = "Test NVS Fixture"
path = "fixtures/nv_preset.bin"
address = "0x08060000"
max_size = "16KiB"
enabled = false            # Unchecked by default; toggle in the dialog table anytime
```

### Schema Reference

#### Top-Level Optional Defaults

| Key | Type | Default | Description |
| :--- | :--- | :--- | :--- |
| `chip` | String | — | Optional chip name hint when the dialog's target chip field is empty |
| `restore_unwritten` | Boolean | `true` | Emit `--restore-unwritten` so flashing a small `.bin` never wipes unrelated bytes sharing the same Flash sector |
| `chip_erase` | Boolean | `false` | Erase the entire chip **on the first enabled image only**; subsequent images automatically use `--restore-unwritten` |
| `verify` | Boolean | `true` | Emit `--verify` after each download |
| `preverify` | Boolean | `false` | Emit `--preverify` to skip writing images whose bytes already match Flash |
| `reset_after` | Boolean | `true` | Emit `--reset` **on the last enabled image only** |
| `allow_erase_all` | Boolean | `false` | Emit `--allow-erase-all` (use with caution on protected memory) |

#### Image Entries (`[[image]]` or `[[images]]`)

| Key | Required | Description |
| :--- | :--- | :--- |
| `path` (alias: `file`) | Yes | Path to the `.bin`, `.hex`, `.elf`, or `.uf2` image (relative to manifest directory first) |
| `name` (alias: `label`) | No | Display label in the preview table and Run console (defaults to filename) |
| `format` (alias: `binary_format`) | No | `"auto"` (default), `"bin"`, `"hex"`, `"elf"`, or `"uf2"` |
| `address` (aliases: `base_address`, `start`, `start_address`) | Required for `.bin` | Target Flash base address (`0x08000000`, `0x0800_0000`, `"0x08000000"`, or decimal) |
| `max_size` (alias: `size`) | No | Maximum allowed payload size (e.g., `"64KiB"`, `0x10000`, `65536`); blocks flashing if exceeded |
| `end_address` (alias: `end`) | No | Exclusive partition end address (alternative to `max_size`) |
| `range` | No | Shorthand `"0x08000000..0x08010000"` or inclusive `"0x08000000..=0x0800FFFF"` setting both `address` and `max_size` |
| `skip` (alias: `skip_bytes`) | No | Leading bytes to skip in a `.bin` file (`--skip`, default `0`) |
| `enabled` | No | Initial checked state in the dialog preview table (`true` by default) |

---

## Safety Guards & Execution Behavior

- **Sector Preservation by Default**: The Flash Image tab defaults to **Restore unwritten sector bytes (`--restore-unwritten`)**. On MCUs with large Flash sectors (e.g., 128 KiB sectors on STM32F4), flashing a small 4 KiB configuration `.bin` will preserve surrounding bytes in that sector instead of erasing them.
- **Safe Multi-Image Ordering**:
  - Images execute sequentially inside a single Run tab (`[1/N]`, `[2/N]`, …) and abort immediately if any step fails.
  - If **Erase entire chip** is selected, `--chip-erase` is passed **only to Step 1**; subsequent steps switch to `--restore-unwritten` so Step 2 never erases Step 1.
  - If **Reset target after flashing** is enabled, `--reset` is passed **only to the final step**.
- **Pre-Flight Validation**:
  - **Blocking errors**: Missing or empty files, missing base address on `.bin`, `skip >= file size`, payload exceeding `max_size` / `end_address`, or overlapping address ranges between two enabled `.bin` images.
  - **Non-blocking warning (asks confirmation)**: A `.bin` range extending outside known chip NVM extents (useful if you intentionally target external QSPI or custom option memory).

---

## Verifying Raw `.bin` Images (Read-Only)

Switch to the **Verify Flash** tab inside the same dialog to compare on-chip Flash against an `.elf`, `.hex`, `.uf2`, or raw `.bin` image without modifying chip memory:

- When a `.bin` file is selected (or **Raw binary (`.bin`)** is chosen in **Format**), **Base address** and **Skip bytes** enable automatically.
- ChipProbe runs `probe-rs verify --binary-format bin --base-address <ADDR> [--skip <N>] <PATH>` (honoring custom `--chip-description-path` YAML targets automatically).
