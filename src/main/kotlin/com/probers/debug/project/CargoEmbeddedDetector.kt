package com.probers.debug.project

import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.model.CargoProbeRsRunnerConfig
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoMetadata.Dependency
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.regex.PatternSyntaxException

/**
 * Discovers embedded Rust firmware targets and inherited Cargo settings across single-crate and
 * multi-member workspaces.
 *
 * Discovery combines `cargo metadata` (when available) with lightweight TOML inspection of
 * `Cargo.toml`, `.cargo/config.toml` (or legacy `.cargo/config`), and `Embed.toml`. Any workspace
 * or package that declares a bare-metal target triple, a `probe-rs`/`probe-run` runner, `Embed.toml`,
 * `defmt`, or `#![no_std]` firmware runtime dependencies is recognized as an embedded target.
 * All workspace config files are treated strictly read-only.
 */
object CargoEmbeddedDetector {
    private val ignoredDirectories = setOf("target", ".git", ".gradle", ".intellijPlatform", "build")
    private val quoted = Regex(""""(?:\\.|[^"\\])*"|'[^']*'""")
    private val runnerWord = Regex(""""[^"]*"|'[^']*'|[^\s"']+""")
    private val dependencyTable = Regex("""(?:(?:target\..+|workspace)\.)?(?:dependencies|dev-dependencies|build-dependencies)""")
    private val bareMetal = Regex("""(?:(?:thumbv|riscv|xtensa)[\w.-]*-none(?:-[\w.-]+)?|avr-[\w.-]+)""")
    private val runtimes = setOf("cortex-m-rt", "riscv-rt", "esp-hal", "embassy-stm32", "embassy-rp", "embassy-nrf")
    private val espChips = setOf("esp32", "esp32c3", "esp32s3", "esp32c6", "esp32h2")
    private val builtInProfiles = setOf("dev", "release", "test", "bench")

    /**
     * Scans `workspaceRoot` (up to depth 3) for embedded Rust firmware packages using `cargo metadata`
     * with a TOML fallback when metadata cannot run.
     */
    fun detectProjects(workspaceRoot: Path): List<EmbeddedCargoProject> =
        detectProjects(workspaceRoot, CargoMetadata::read)

    /**
     * Fast, subprocess-free check that inspects only `Cargo.toml`, `.cargo/config.toml`,
     * `Embed.toml`, `memory.x`, and binary source headers to decide whether `workspaceRoot`
     * contains any embedded Rust firmware target. Used by startup gates so plain host Rust
     * projects never spawn `cargo metadata`.
     */
    fun hasEmbeddedProjectFast(workspaceRoot: Path): Boolean =
        detectProjects(workspaceRoot) { null }.isNotEmpty()

    internal fun detectProjects(workspaceRoot: Path, metadataReader: (Path) -> CargoMetadata?): List<EmbeddedCargoProject> {
        val root = workspaceRoot.toAbsolutePath().normalize()
        if (!Files.isDirectory(root)) return emptyList()
        return buildList {
            fun scan(dir: Path, depth: Int) {
                val manifest = tables(dir.resolve("Cargo.toml"))
                val metadata = if (Files.isRegularFile(dir.resolve("Cargo.toml"))) metadataReader(dir) else null
                if (metadata != null) {
                    val workspace = Workspace(metadata.root, metadata.packages.map { it.directory })
                    for (pkg in metadata.packages) {
                        if (dir != metadata.root && dir != pkg.directory) continue
                        readProject(pkg.directory, tables(pkg.directory.resolve("Cargo.toml")), workspace, pkg, metadata.targetDir)?.let(::add)
                    }
                    if (metadata.packages.size > 1 || dir != metadata.root || manifest.any { it.name == "workspace" }) return
                } else {
                    val workspace = workspaceAt(dir, manifest)
                    if (workspace != null) {
                        for (member in workspace.members) {
                            val memberManifest = if (member == dir) manifest else tables(member.resolve("Cargo.toml"))
                            readProject(member, memberManifest, workspace)?.let(::add)
                        }
                        return
                    }
                    if (manifest.any { it.name == "package" }) {
                        readProject(dir, manifest, owningWorkspace(dir))?.let(::add)
                    }
                }
                if (depth < 3) children(dir).filter(::isProjectDirectory).forEach { scan(it, depth + 1) }
            }
            scan(root, 0)
        }
    }

    /** IDE context actions run synchronously. Only inspect the one enclosing manifest there. */
    internal fun detectPackageFromToml(directory: Path): EmbeddedCargoProject? {
        val dir = directory.toAbsolutePath().normalize()
        return readProject(dir, tables(dir.resolve("Cargo.toml")), owningWorkspace(dir))
    }

    /**
     * Resolves the effective Cargo `target` directory for `projectOrWorkspaceDir`, honoring
     * `[build] target-dir` inherited from `.cargo/config.toml` before falling back to `<root>/target`.
     */
    fun resolveTargetDirectory(projectOrWorkspaceDir: Path): Path {
        val dir = projectOrWorkspaceDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(dir)
        return targetDirectory(dir, workspace, cargoConfig(configDirectories(dir, workspace)))
    }

    fun detectCustomProfiles(baseDir: Path): List<String> {
        val dir = baseDir.toAbsolutePath().normalize()
        val manifests = listOfNotNull(owningWorkspace(dir)?.root, dir).distinct()
        return buildSet {
            for (manifestDir in manifests) {
                for (table in tables(manifestDir.resolve("Cargo.toml"))) {
                    val keys = table.keys
                    if (keys.size == 2 && keys[0] == "profile" &&
                        keys[1].isNotEmpty() && keys[1] !in builtInProfiles) {
                        add(keys[1])
                    }
                }
            }
        }.toList()
    }

    fun findPackageDirectoryForBinary(baseDir: Path, binaryName: String): Path? {
        val base = baseDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(base)
        val candidates = if (workspace != null && base == workspace.root) workspace.members
            else listOf(base) + workspace?.members.orEmpty()
        return binaryOwner(candidates.distinct(), binaryName)
    }

    internal fun uniquePackageForBuild(base: Path, binaryName: String): Path? {
        val current = tables(base.resolve("Cargo.toml"))
        if (binaryName in binaries(base, current)) return base
        return packageDirectories(base).singleOrNull { dir ->
            binaryName in binaries(dir, tables(dir.resolve("Cargo.toml")))
        }
    }

    private fun binaryOwner(candidates: List<Path>, binaryName: String): Path? =
        candidates.firstOrNull { dir ->
            binaryName in binaries(dir, tables(dir.resolve("Cargo.toml"))).keys
        }

    internal data class CargoEnvironment(val workspaceRoot: Path?, val packageDir: Path, val defaults: Map<String, String>)

    internal fun environmentForBinary(baseDir: Path, binaryName: String): CargoEnvironment {
        val base = baseDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(base)
        val member = if (workspace != null && base == workspace.root && binaryName.isNotBlank()) {
            binaryOwner(workspace.members, binaryName) ?: base
        } else base
        val defaults = cargoEnvironment(cargoConfig(configDirectories(member, workspace)))
        return CargoEnvironment(workspace?.root, member, defaults)
    }

    internal fun isPackageDirectory(dir: Path): Boolean =
        packageName(dir) != null

    internal fun packageName(dir: Path): String? = tables(dir.resolve("Cargo.toml")).value("package", "name")

    internal fun packageDirectories(dir: Path): List<Path> =
        owningWorkspace(dir)?.members ?: listOf(dir)

    internal fun configuredBuildTarget(dir: Path): String? =
        cargoConfig(configDirectories(dir, owningWorkspace(dir)))
            .firstOrNull { it.table == "build" && it.key == "target" }?.raw?.let(::string)

    /**
     * Resolves the effective `[target.<...>] runner` configured for `dir` (walking up Cargo config
     * directories) and parses `probe-rs` CLI flags into structured defaults plus extra CLI arguments.
     */
    fun detectProbeRsRunner(dir: Path, targetTriple: String? = null): CargoProbeRsRunnerConfig? {
        val base = dir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(base)
        val config = cargoConfig(configDirectories(base, workspace))
        val effectiveTriple = targetTriple?.takeIf { it.isNotBlank() }
            ?: config.firstOrNull { it.table == "build" && it.key == "target" }?.raw?.let(::string)
            ?: tables(base.resolve("Cargo.toml")).value("build", "target")
        val runners = config.filter { it.key == "runner" && it.table.startsWith("target.") }
        return selectProbeRsRunner(runners, effectiveTriple)
    }

    internal fun workspaceRootFor(dir: Path): Path? =
        owningWorkspace(dir.toAbsolutePath().normalize())?.root

    internal fun binaryForSource(dir: Path, source: Path): String? {
        val base = dir.toAbsolutePath().normalize()
        val file = base.resolve(source).normalize()
        val manifest = tables(base.resolve("Cargo.toml"))
        val bins = binaries(base, manifest)
        if (file == base.resolve("Cargo.toml")) return defaultBinary(manifest, bins.keys)
        return bins.entries.firstOrNull { it.value == file }?.key
    }

    private data class Workspace(val root: Path, val members: List<Path>)

    private fun owningWorkspace(dir: Path): Workspace? =
        generateSequence(dir) { it.parent }.take(5).mapNotNull { ancestor ->
            workspaceAt(ancestor, tables(ancestor.resolve("Cargo.toml")))
        }.firstOrNull { it.root == dir || dir in it.members }

    private fun workspaceAt(dir: Path, manifest: List<Table>): Workspace? {
        val workspace = manifest.firstOrNull { it.name == "workspace" } ?: return null
        fun paths(key: String) = strings(workspace.fields[key]).flatMap { expandMember(dir, it) }
        val members = paths("members").toMutableSet()
        val rootPackage = manifest.any { it.name == "package" }
        if (rootPackage) members.add(dir)
        members.removeAll(paths("exclude").toSet())
        val defaults = if (rootPackage && "default-members" !in workspace.fields) listOf(dir) else paths("default-members")
        return Workspace(dir, (defaults.filter { it in members } + members).distinct())
    }

    // Expand only the requested path components to avoid traversing generated build trees.
    private fun expandMember(root: Path, pattern: String): List<Path> {
        // Glob characters are invalid in Windows Paths. Resolve a component only after expanding its glob.
        val relative = pattern.replace(root.fileSystem.separator, "/")
        if (relative.startsWith('/') || relative.getOrNull(1) == ':') return emptyList()
        var dirs = listOf(root)
        for (text in relative.split('/').filter { it.isNotEmpty() }) {
            dirs = if (text.any { it in "*?[{" }) {
                val matcher = try {
                    root.fileSystem.getPathMatcher("glob:$text")
                } catch (_: PatternSyntaxException) {
                    return emptyList()
                }
                dirs.flatMap(::children).filter { isProjectDirectory(it) && matcher.matches(it.fileName) }
            } else {
                dirs.mapNotNull { resolvePath(it, text) }.filter { Files.isDirectory(it) }
            }
        }
        return dirs.filter { Files.isRegularFile(it.resolve("Cargo.toml")) }
    }

    private fun configDirectories(dir: Path, workspace: Workspace?): List<Path> {
        val root = workspace?.root
        val ancestors = generateSequence(dir) { if (it == root) null else it.parent }
        return if (root != null && dir.startsWith(root)) ancestors.toList() else ancestors.take(5).toList()
    }

    private data class Setting(
        val table: String,
        val key: String,
        val raw: String,
        val baseDir: Path,
        val sourceFile: Path? = null
    )

    private fun cargoConfig(dirs: List<Path>): List<Setting> = dirs.flatMap { dir ->
        val file = listOf(".cargo/config.toml", ".cargo/config").map(dir::resolve).firstOrNull(Files::isRegularFile)
        settings(dir, file)
    }.distinctBy { it.table to it.key }

    private fun settings(dir: Path, file: Path?): List<Setting> =
        file?.let(::tables).orEmpty().flatMap { table ->
            table.fields.map { (key, raw) -> Setting(table.name, key, raw, dir, file) }
        }

    private fun targetDirectory(dir: Path, workspace: Workspace?, config: List<Setting>): Path {
        val setting = config.firstOrNull { it.table == "build" && it.key == "target-dir" }
        return setting?.raw?.let(::string)?.let { resolvePath(setting.baseDir, it) }
            ?: (workspace?.root ?: dir).resolve("target")
    }

    private fun readProject(dir: Path, manifest: List<Table>, workspace: Workspace?,
                            metadata: CargoMetadata.Package? = null, metadataTargetDir: Path? = null): EmbeddedCargoProject? {
        val name = metadata?.name ?: manifest.value("package", "name") ?: return null
        val tomlBinaries by lazy { binaries(dir, manifest) }
        val sources = metadata?.binaries?.mapValues { (name, bin) -> bin.source ?: tomlBinaries[name] } ?: tomlBinaries
        val evidence = sources.mapValues { (_, path) -> path?.let(::sourceEvidence) ?: SourceEvidence.UNKNOWN }
        val bins = evidence.filterValues { it != SourceEvidence.HOST }.keys.toList()
        if (bins.isEmpty()) return null
        val dirs = configDirectories(dir, workspace)
        val config = cargoConfig(dirs)
        val embedFiles = dirs.map { it.resolve("Embed.toml") }.filter(Files::isRegularFile)
        val embed = embedFiles.flatMap { settings(it.parent, it) }.distinctBy { it.table to it.key }
        val triple = config.firstOrNull { it.table == "build" && it.key == "target" }?.raw?.let(::string)
            ?: manifest.value("build", "target")
        val runners = config.filter { it.key == "runner" && it.table.startsWith("target.") }
        val deps = metadata?.dependencies ?: dependencies(manifest, workspace)
        val parsedRunner = selectProbeRsRunner(runners, triple)
        val chip = parsedRunner?.chip
            ?: runners.sortedBy { runnerSelectorRank(it.table, triple) }.firstNotNullOfOrNull { runnerChip(it.raw) }
            ?: embed.firstOrNull { it.table == "default.general" && it.key == "chip" }?.raw?.let(::string)
            ?: embed.firstNotNullOfOrNull { if (it.key == "chip") string(it.raw) else null }
            ?: deps.firstNotNullOfOrNull(::featureChip)
        val env = cargoEnvironment(config)
        val defmtConfig = "DEFMT_LOG" in env || config.any { it.key == "rustflags" && "-Tdefmt.x" in it.raw }
        // A workspace-wide cross-target runner is often also visible to a native host tool.
        // Without an active bare-metal build target, require a signal from the member itself.
        if (workspace != null && workspace.members.size > 1 && triple?.matches(bareMetal) != true) {
            val localConfig = dir != workspace.root &&
                (embedFiles.any { it.parent == dir } || runners.any { it.baseDir == dir && "probe-" in it.raw })
            if (!localConfig && deps.none { it.name in runtimes || it.name in setOf("cortex-m", "defmt-rtt") || featureChip(it) != null } &&
                !Files.isRegularFile(dir.resolve("memory.x")) && SourceEvidence.NO_STD !in evidence.values) return null
        }
        if (chip == null && embedFiles.isEmpty() && triple?.matches(bareMetal) != true && !defmtConfig &&
            runners.none { "probe-rs" in it.raw || "probe-run" in it.raw } &&
            deps.none { it.name in runtimes } && SourceEvidence.NO_STD !in evidence.values
        ) return null

        val defaultBin = metadata?.defaultRun?.takeIf { it in bins } ?: defaultBinary(manifest, bins)
        val targetDir = metadataTargetDir ?: targetDirectory(dir, workspace, config)
        val elf = resolvePath(targetDir, triple.orEmpty())?.resolve("debug")?.let { debug ->
            defaultBin?.let { resolvePath(debug, it) }
        }
        return EmbeddedCargoProject(
            name = name,
            projectDir = dir.toString(),
            manifestPath = dir.resolve("Cargo.toml").toString(),
            chip = chip,
            targetTriple = triple,
            binaryTargets = bins,
            defaultElfPath = elf?.toString(),
            usesDefmt = defmtConfig || deps.any { it.name == "defmt" || it.name == "defmt-rtt" },
            svdCandidatePath = findSvd(dir, targetDir)?.toString(),
            defaultBinary = defaultBin,
            targetDirectory = targetDir.toString(),
            workspaceRoot = workspace?.root?.toString(),
            cargoEnv = env,
            binaryRequiredFeatures = metadata?.binaries?.filterKeys { it in bins }
                ?.mapValues { it.value.requiredFeatures }?.filterValues { it.isNotEmpty() }
                ?: manifest.filter { it.name == "[bin]" }.mapNotNull {
                    val bin = it.fields["name"]?.let(::string)?.takeIf { it in bins } ?: return@mapNotNull null
                    strings(it.fields["required-features"]).takeIf(List<String>::isNotEmpty)?.let { features -> bin to features }
                }.toMap(),
            runnerConfig = parsedRunner
        )
    }

    private enum class SourceEvidence { HOST, NO_STD, UNKNOWN }

    private val noStd = Regex("""(?m)^\s*#!\s*\[\s*(?:no_std\b|cfg_attr\s*\([^\]]*\bno_std\b)""")
    private val hostImport = Regex("""^(?:pub\s+)?(?:use\s+(?:::)?std\s*::|extern\s+crate\s+std\s*;)""")
    private val mainStart = Regex("""^fn\s+main\s*\(\s*\)\s*\{\s*""")
    private val hostCall = Regex("""^(?:let\s+(?:mut\s+)?\w+\s*=\s*)?(?:::)?std::(?:env|fs|net|process|thread)::""")

    private fun sourceEvidence(source: Path): SourceEvidence = try {
        Files.newBufferedReader(source).use { reader ->
            val buffer = CharArray(8192)
            val prefix = String(buffer, 0, reader.read(buffer).coerceAtLeast(0))
            if (noStd.containsMatchIn(prefix)) return@use SourceEvidence.NO_STD
            // Only inspect unconditional imports and the start of main. A cfg attribute, macro,
            // string literal, inline module, or any unfamiliar syntax makes the answer unknown.
            var inMain = false
            for (sourceLine in prefix.lineSequence()) {
                var line = sourceLine.trimStart()
                if (line.isBlank() || line.startsWith("//")) continue
                if (!inMain) mainStart.find(line)?.let { start ->
                    inMain = true
                    line = line.substring(start.range.last + 1)
                }
                if (line.isEmpty()) continue
                if (hostImport.containsMatchIn(line) || (inMain && hostCall.containsMatchIn(line))) return@use SourceEvidence.HOST
                if (!line.startsWith("use ") || !line.trimEnd().endsWith(';') || " as std" in line) break
            }
            SourceEvidence.UNKNOWN
        }
    } catch (_: IOException) {
        SourceEvidence.UNKNOWN
    }

    private fun cargoEnvironment(config: List<Setting>): Map<String, String> =
        config.filter { it.table == "env" }.mapNotNull { setting ->
            environmentValue(setting)?.let { setting.key to it }
        }.toMap()

    private fun environmentValue(setting: Setting): String? {
        string(setting.raw)?.let { return it }
        val fields = inlineFields(setting.raw)
        val value = fields["value"]?.let(::string) ?: return null
        return if (fields["relative"] == "true") resolvePath(setting.baseDir, value)?.toString() else value
    }

    private fun resolvePath(base: Path, value: String): Path? = try {
        base.resolve(value).normalize()
    } catch (_: InvalidPathException) {
        null
    }

    private fun binaries(dir: Path, manifest: List<Table>): Map<String, Path?> {
        val pkg = manifest.firstOrNull { it.name == "package" } ?: return emptyMap()
        val packageName = pkg.fields["name"]?.let(::string) ?: return emptyMap()
        val implicit = buildMap<String, Path> {
            val main = dir.resolve("src/main.rs")
            if (Files.isRegularFile(main)) put(packageName, main)
            for (file in children(dir.resolve("src/bin"))) {
                val name = file.fileName.toString()
                if (name.endsWith(".rs") && Files.isRegularFile(file)) put(name.removeSuffix(".rs"), file)
                val nestedMain = file.resolve("main.rs")
                if (Files.isRegularFile(nestedMain)) put(name, nestedMain)
            }
        }
        return buildMap {
            for (bin in manifest.filter { it.name == "[bin]" }) {
                val name = bin.fields["name"]?.let(::string) ?: continue
                val path = bin.fields["path"]?.let(::string)?.let { resolvePath(dir, it) } ?: implicit[name]
                put(name, path)
            }
            if (pkg.fields["autobins"] != "false") {
                for ((name, path) in implicit) if (name !in keys && path !in values) put(name, path)
            }
        }
    }

    private fun defaultBinary(manifest: List<Table>, bins: Collection<String>): String? =
        manifest.value("package", "default-run")?.takeIf { it in bins } ?: bins.firstOrNull()

    private fun runnerSelectorRank(table: String, triple: String?): Int {
        val selector = table.removePrefix("target.")
        return when {
            triple != null && selector == triple -> 0
            selector.startsWith("cfg(") -> 1
            else -> 2
        }
    }

    private fun tokenizeRunner(raw: String): List<String>? =
        if (raw.startsWith("[")) strings(raw)
        else string(raw)?.let { text -> runnerWord.findAll(text).map { unquote(it.value) }.toList() }

    private fun selectProbeRsRunner(runners: List<Setting>, triple: String?): CargoProbeRsRunnerConfig? =
        runners.sortedBy { runnerSelectorRank(it.table, triple) }
            .firstNotNullOfOrNull { parseProbeRsRunnerSetting(it) }

    private fun parseProbeRsRunnerSetting(setting: Setting): CargoProbeRsRunnerConfig? {
        val words = tokenizeRunner(setting.raw)?.filter { it.isNotEmpty() } ?: return null
        return parseProbeRsRunnerTokens(words, setting.baseDir, setting.sourceFile?.toString().orEmpty())
    }

    /**
     * Parses `[target.<...>] runner` tokens for `probe-rs` (`run`/`attach`/`download`) into structured
     * defaults plus residual CLI flags. Returns `null` for unrelated runners (e.g. `elf2uf2-rs`,
     * `espflash`, `qemu`, or `probe-rs gdb`) so incompatible flags are never forwarded to `probe-rs`.
     */
    internal fun parseProbeRsRunnerTokens(
        words: List<String>,
        baseDir: Path? = null,
        sourceFile: String = ""
    ): CargoProbeRsRunnerConfig? {
        if (words.isEmpty()) return null
        val exeName = File(words[0]).name.lowercase()
        val isProbeRs = exeName == "probe-rs" || exeName == "probe-rs.exe" ||
            exeName == "probe-rs-cli" || exeName == "probe-rs-cli.exe"
        if (!isProbeRs) return null

        var idx = 1
        // Skip the standard probe-rs execution subcommand if present; reject unrelated subcommands (e.g. gdb/trace).
        if (idx < words.size && !words[idx].startsWith("-")) {
            val sub = words[idx].lowercase()
            if (sub !in setOf("run", "attach", "download")) return null
            idx++
        }

        // Track explicit presence of each flag so unspecified options stay null (allowing IDE defaults
        // and three-way sync to distinguish "omitted in config.toml" from an explicit setting).
        var chip: String? = null
        var probeSelector: String? = null
        var wireProtocol: WireProtocol? = null
        var speedKhz: Int? = null
        var connectUnderReset: Boolean? = null
        var allowEraseAll: Boolean? = null
        var flashEraseMode: FlashEraseMode? = null
        var preverify: Boolean? = null
        var verify: Boolean? = null
        var catchHardfault: Boolean? = null
        var catchReset: Boolean? = null
        var chipDescriptionPath: String? = null
        val extraTokens = mutableListOf<String>()

        fun consumeValue(flag: String, inlineValue: String?): String? {
            if (inlineValue != null) return inlineValue
            val next = words.getOrNull(idx + 1) ?: return null
            if (next.startsWith("-") && flag !in setOf("--log-format", "--semihosting-file")) return null
            idx++
            return next
        }

        while (idx < words.size) {
            val token = words[idx]
            if (token == "--") {
                extraTokens.addAll(words.subList(idx, words.size))
                break
            }
            val eq = token.indexOf('=')
            val flag = if (eq > 0 && token.startsWith("--")) token.substring(0, eq) else token
            val inlineVal = if (eq > 0 && token.startsWith("--")) token.substring(eq + 1) else null

            when (flag) {
                "--chip" -> consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { chip = it }
                "--probe" -> consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { probeSelector = it }
                "--protocol" -> consumeValue(flag, inlineVal)?.let { value ->
                    WireProtocol.entries.firstOrNull { it.dapValue.equals(value, ignoreCase = true) }?.let { wireProtocol = it }
                }
                "--speed" -> consumeValue(flag, inlineVal)?.toIntOrNull()?.takeIf { it > 0 }?.let { speedKhz = it }
                "--connect-under-reset" -> connectUnderReset = true
                "--allow-erase-all" -> allowEraseAll = true
                "--chip-erase" -> flashEraseMode = FlashEraseMode.FULL_CHIP_ERASE
                "--restore-unwritten" -> flashEraseMode = FlashEraseMode.RESTORE_UNWRITTEN
                "--preverify" -> preverify = true
                "--verify" -> verify = true
                "--catch-hardfault" -> catchHardfault = true
                "--no-catch-hardfault" -> catchHardfault = false
                "--catch-reset" -> catchReset = true
                "--no-catch-reset" -> catchReset = false
                "--chip-description-path" -> consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { rawPath ->
                    chipDescriptionPath = resolveRunnerPath(baseDir, rawPath)
                }
                "--non-interactive" -> Unit
                else -> extraTokens.add(token)
            }
            idx++
        }

        return CargoProbeRsRunnerConfig(
            sourceFile = sourceFile,
            rawCommand = ParametersListUtil.join(words),
            chip = chip,
            probeSelector = probeSelector,
            wireProtocol = wireProtocol,
            speedKhz = speedKhz,
            connectUnderReset = connectUnderReset,
            allowEraseAll = allowEraseAll,
            flashEraseMode = flashEraseMode,
            preverifyBeforeFlashing = preverify,
            verifyAfterFlashing = verify,
            catchHardfault = catchHardfault,
            catchReset = catchReset,
            chipDescriptionPath = chipDescriptionPath,
            extraArgs = ParametersListUtil.join(extraTokens)
        )
    }

    private fun resolveRunnerPath(baseDir: Path?, rawPath: String): String {
        val candidate = File(rawPath)
        if (candidate.isAbsolute || baseDir == null) return rawPath
        val resolved = resolvePath(baseDir, rawPath) ?: return rawPath
        return if (Files.exists(resolved)) resolved.toString() else rawPath
    }

    private fun runnerChip(raw: String): String? {
        val words = tokenizeRunner(raw) ?: return null
        val index = words.indexOfFirst { it == "--chip" || it.startsWith("--chip=") }
        if (index < 0) return null
        val chip = if (words[index] == "--chip") words.getOrNull(index + 1) else words[index].substringAfter('=')
        return chip?.takeIf { it.isNotBlank() && !it.startsWith('-') }
    }

    private fun dependencies(manifest: List<Table>, workspace: Workspace?): List<Dependency> {
        val inherited by lazy {
            val rootManifest = workspace?.root?.resolve("Cargo.toml")?.let(::tables).orEmpty()
            dependencyFields(rootManifest.filter { it.name.startsWith("workspace.") }).toMap()
        }
        return dependencyFields(manifest.filterNot { it.name.startsWith("workspace.") }).map { (key, fields) ->
            val defaults = if (fields["workspace"] == "true") inherited[key].orEmpty() else emptyMap()
            Dependency((fields["package"] ?: defaults["package"])?.let(::string) ?: key,
                strings(fields["features"]) + strings(defaults["features"]))
        }
    }

    private fun dependencyFields(tables: List<Table>): List<Pair<String, Map<String, String>>> = buildList {
        for (table in tables) {
            val section = table.name
            if (dependencyTable.matches(section)) {
                table.fields.forEach { (key, raw) -> add(key to inlineFields(raw)) }
            } else if (dependencyTable.matches(section.substringBeforeLast('.', ""))) {
                add(section.substringAfterLast('.') to table.fields)
            }
        }
    }

    private fun featureChip(dep: Dependency): String? = when (dep.name) {
        "stm32-metapac", "embassy-stm32" -> dep.features.firstOrNull { it.matches(Regex("stm32[a-z][a-z0-9]+")) }?.uppercase()
        "embassy-nrf" -> "nRF52840_xxAA".takeIf { "nrf52840" in dep.features }
        "esp-hal", "esp-backtrace" -> dep.features.firstOrNull { it in espChips }
        "rp2040-hal" -> "RP2040"
        "embassy-rp" -> "RP2040".takeIf { "rp2040" in dep.features }
        else -> null
    }

    private fun findSvd(dir: Path, targetDir: Path): Path? {
        val entries = children(dir)
        entries.firstOrNull { it.fileName.toString().endsWith(".svd", true) && Files.isRegularFile(it) }
            ?.let { return it }
        return entries.firstNotNullOfOrNull {
            if (it != targetDir && isProjectDirectory(it) && !Files.isRegularFile(it.resolve("Cargo.toml"))) {
                findSvd(it, targetDir)
            } else null
        }
    }

    private fun children(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { it.sorted() }
    } catch (_: IOException) {
        emptyList()
    } catch (_: DirectoryIteratorException) {
        emptyList()
    }

    private fun isProjectDirectory(path: Path): Boolean =
        path.fileName.toString() !in ignoredDirectories && Files.isDirectory(path, NOFOLLOW_LINKS)

    private class Table(val keys: List<String> = emptyList()) {
        val name = keys.joinToString(".")
        val fields = linkedMapOf<String, String>()
    }

    private fun List<Table>.value(table: String, key: String): String? =
        firstOrNull { it.name == table }?.fields?.get(key)?.let(::string)

    private fun string(raw: String): String? = raw.takeIf(quoted::matches)?.let(::unquote)

    private fun strings(raw: String?): List<String> =
        if (raw?.startsWith('[') == true) quoted.findAll(raw).map { unquote(it.value) }.toList() else emptyList()

    private fun unquote(text: String): String = when {
        text.startsWith('"') && text.endsWith('"') -> text.removeSurrounding("\"")
            .replace("\\\"", "\"").replace("\\\\", "\\")
        else -> text.removeSurrounding("'")
    }

    private fun inlineFields(raw: String): Map<String, String> {
        if (!raw.startsWith('{') || !raw.endsWith('}')) return emptyMap()
        return split(raw.substring(1, raw.lastIndex), ',').mapNotNull { field ->
            if ('=' !in field) null else unquote(field.substringBefore('=').trim()) to field.substringAfter('=').trim()
        }.toMap()
    }

    // Split only at top level, keeping quoted selectors, commas in env values and arrays of features intact.
    private fun split(text: String, separator: Char): List<String> = buildList {
        var quote = ' '
        var escaped = false
        var nesting = 0
        var start = 0
        for ((index, ch) in text.withIndex()) {
            when {
                escaped -> escaped = false
                quote == '"' && ch == '\\' -> escaped = true
                quote != ' ' && ch == quote -> quote = ' '
                quote != ' ' -> Unit
                ch in "\"'" -> quote = ch
                ch == '[' || ch == '{' -> nesting++
                ch == ']' || ch == '}' -> nesting--
                ch == separator && nesting == 0 -> {
                    add(text.substring(start, index))
                    start = index + 1
                }
            }
        }
        add(text.substring(start))
    }

    // Retain each [[bin]] table separately so explicit names can be associated with their source paths.
    private fun tables(path: Path): List<Table> {
        if (!Files.isRegularFile(path)) return emptyList()
        val lines = try {
            Files.readAllLines(path)
        } catch (_: IOException) {
            return emptyList()
        }
        return buildList {
            var table = Table().also(::add)
            var index = 0
            while (index < lines.size) {
                val line = uncomment(lines[index++]).trim()
                if (line.startsWith('[') && line.endsWith(']')) {
                    val keys = split(line.substring(1, line.lastIndex), '.').map { unquote(it.trim()) }
                    table = Table(keys).also(::add)
                } else if ('=' in line) {
                    val key = unquote(line.substringBefore('=').trim())
                    val value = line.substringAfter('=').trim()
                    val raw = buildString {
                        append(value)
                        // A multiline description or metadata string may itself contain apparent table headers.
                        val delimiter = when {
                            value.startsWith("\"\"\"") -> "\"\"\""
                            value.startsWith("'''") -> "'''"
                            else -> null
                        }
                        if (delimiter != null) {
                            var part = value.substring(delimiter.length)
                            while (!part.contains(delimiter) && index < lines.size) {
                                part = lines[index++]
                                append('\n').append(part)
                            }
                            return@buildString
                        }
                        val closing = when (firstOrNull()) {
                            '[' -> ']'
                            '{' -> '}'
                            else -> null
                        }
                        if (closing != null) {
                            while (!endsWith(closing) && index < lines.size) append(' ').append(uncomment(lines[index++]).trim())
                        }
                    }
                    table.fields[key] = raw
                }
            }
        }
    }

    private fun uncomment(line: String): String {
        var delimiter = ' '
        var escaped = false
        for ((index, ch) in line.withIndex()) {
            when {
                escaped -> escaped = false
                delimiter == '"' && ch == '\\' -> escaped = true
                delimiter != ' ' && ch == delimiter -> delimiter = ' '
                delimiter == ' ' && ch in "\"'" -> delimiter = ch
                delimiter == ' ' && ch == '#' -> return line.substring(0, index)
            }
        }
        return line
    }
}
