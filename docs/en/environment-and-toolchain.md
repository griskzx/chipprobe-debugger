# Environment Variables, Toolchain & Plugin Settings

[Back to README](../../README.md) | [简体中文](../zh-CN/environment-and-toolchain.md)

Open **Settings | Tools | ChipProbe Debugger** to configure the `probe-rs` executable, project environment variables, stepping defaults, and plugin display language.

---

## `probe-rs` Toolchain Management

ChipProbe supports three executable modes:

1. **Automatic or IDE-managed** *(default)* — Uses the IDE-managed copy if installed, otherwise searches your system `PATH`.
2. **Use IDE-managed `probe-rs`** — Click **Download / Install** to fetch an official GitHub release archive (verified by SHA-256) into the IDE's managed tools directory without touching your global Cargo installation.
3. **Custom executable** — Point to any specific `probe-rs` binary on disk.

You can copy the resolved `probe-rs` executable path directly from the settings page.

---

## Shared Project Environment Variables (`.env`)

ChipProbe watches project `.env` files (plus any extra `.env` files configured in Settings) and merges manual key-value entries with deterministic precedence:

```text
Manual entries in ChipProbe Settings  >  Project .env files  >  Inherited IDE / OS environment
```

When variables are saved or a watched `.env` file changes, ChipProbe automatically synchronizes them to:

- ChipProbe Run, Debug, Build, and Flash tools
- New IDE terminal tabs
- Official Cargo run configurations *(explicit variables configured directly inside a Cargo run configuration always take precedence)*
- RustRover Cargo build, External Linters, and Rustfmt settings

### Refreshing Already-Open Terminals

New terminal tabs receive updated variables automatically. For an already-open POSIX shell (Git Bash, zsh, bash), reload updated values from the project root with:

```sh
. ./.idea/chipprobe/chipprobe-env.sh
```

---

## Stepping & Language Settings

- **Skip Rust stdlib, dependency crates (Step Over), and unmapped frames while stepping**: Enabled by default for clean user-code stepping; uncheck to step directly into standard library / dependency internals.
- **Plugin Language**: Switch between **Follow IDE**, **English**, and **简体中文**. Applying the change updates the ChipProbe sidebar and menus immediately.
