package com.probers.debug.project

import com.probers.debug.model.EmbeddedCargoProject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

object CargoEmbeddedDetector {
    private val ignoredDirectories = setOf("target", ".git", ".gradle", ".intellijPlatform", "build")
    private val quoted = Regex(""""(?:\\.|[^"\\])*"|'[^']*'""")
    private val runnerWord = Regex(""""[^"]*"|'[^']*'|[^\s"']+""")
    private val dependencyTable = Regex("""(?:^|\.)(?:dependencies|dev-dependencies|build-dependencies)$""")
    private val defmtPackage = Regex("""\bpackage\s*=\s*["']defmt["']""")

    fun detectProjects(workspaceRoot: Path): List<EmbeddedCargoProject> {
        val root = workspaceRoot.toAbsolutePath().normalize()
        if (!Files.isDirectory(root)) return emptyList()
        return buildList {
            fun scan(dir: Path, depth: Int) {
                readProject(dir)?.let { add(it) }
                if (depth < 3) children(dir).filter(::isProjectDirectory).forEach { scan(it, depth + 1) }
            }
            scan(root, 0)
        }
    }

    private fun readProject(dir: Path): EmbeddedCargoProject? {
        val manifestPath = dir.resolve("Cargo.toml")
        if (!Files.isRegularFile(manifestPath)) return null
        val configPath = listOf(".cargo/config.toml", ".cargo/config")
            .map(dir::resolve).firstOrNull { Files.isRegularFile(it) }
        val embedPath = dir.resolve("Embed.toml").takeIf { Files.isRegularFile(it) }
        if (configPath == null && embedPath == null) return null

        val manifest = entries(manifestPath)
        val name = manifest.value("package", "name") ?: return null
        val config = configPath?.let(::entries).orEmpty()
        val embed = embedPath?.let(::entries).orEmpty()
        val triple = config.value("build", "target")
        val bins = manifest.filter { it.table == "[bin]" && it.key == "name" }
            .mapNotNull { it.stringValue() }.distinct()
            .ifEmpty { if (Files.isRegularFile(dir.resolve("src/main.rs"))) listOf(name) else emptyList() }
        val defaultBin = manifest.value("package", "default-run")?.takeIf { it in bins } ?: bins.firstOrNull()
        val elf = try {
            defaultBin?.let { dir.resolve("target").resolve(triple.orEmpty()).resolve("debug").resolve(it) }
        } catch (_: InvalidPathException) {
            null
        }
        val runners = config.filter { it.key == "runner" && it.table.startsWith("target.") }
        val targetRunner = runners.firstOrNull { unquote(it.table.removePrefix("target.")) == triple }
        val chip = targetRunner?.let(::runnerChip)
            ?: runners.firstNotNullOfOrNull { runner ->
                val selector = unquote(runner.table.removePrefix("target."))
                if (triple == null || selector.startsWith("cfg(")) runnerChip(runner) else null
            }
            ?: embed.value("default.general", "chip")
            ?: embed.firstOrNull { it.key == "chip" }?.stringValue()

        return EmbeddedCargoProject(
            name = name,
            projectDir = dir.toString(),
            manifestPath = manifestPath.toString(),
            chip = chip,
            targetTriple = triple,
            binaryTargets = bins,
            defaultElfPath = elf?.toString(),
            usesDefmt = manifest.any(::isDefmtDependency) || config.any {
                (it.table == "env" && it.key == "DEFMT_LOG") ||
                    (it.key == "rustflags" && "-Tdefmt.x" in it.raw)
            },
            svdCandidatePath = findSvd(dir)?.toString()
        )
    }

    private fun runnerChip(entry: Entry): String? {
        val words = if (entry.raw.startsWith("[")) {
            quoted.findAll(entry.raw).map { unquote(it.value) }.toList()
        } else {
            runnerWord.findAll(entry.stringValue() ?: return null).map { unquote(it.value) }.toList()
        }
        val index = words.indexOfFirst { it == "--chip" || it.startsWith("--chip=") }
        if (index < 0) return null
        val chip = if (words[index] == "--chip") words.getOrNull(index + 1) else words[index].substringAfter('=')
        return chip?.takeIf { it.isNotBlank() && !it.startsWith('-') }
    }

    private fun isDefmtDependency(entry: Entry): Boolean {
        if (dependencyTable.containsMatchIn(entry.table)) {
            return entry.key in setOf("defmt", "defmt-rtt") || defmtPackage.containsMatchIn(entry.raw)
        }
        val parent = entry.table.substringBeforeLast('.', "")
        if (!dependencyTable.containsMatchIn(parent)) return false
        return unquote(entry.table.substringAfterLast('.')) in setOf("defmt", "defmt-rtt") ||
            (entry.key == "package" && entry.stringValue() == "defmt")
    }

    private fun findSvd(dir: Path): Path? {
        val entries = children(dir)
        entries.firstOrNull { it.fileName.toString().endsWith(".svd", true) && Files.isRegularFile(it) }
            ?.let { return it }
        return entries.firstNotNullOfOrNull {
            if (isProjectDirectory(it) && !Files.isRegularFile(it.resolve("Cargo.toml"))) findSvd(it) else null
        }
    }

    private fun children(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { it.sorted() }
    } catch (_: IOException) {
        emptyList()
    } catch (_: java.nio.file.DirectoryIteratorException) {
        emptyList()
    }

    private fun isProjectDirectory(path: Path): Boolean =
        path.fileName.toString() !in ignoredDirectories && Files.isDirectory(path, NOFOLLOW_LINKS)

    private data class Entry(val table: String, val key: String, val raw: String) {
        fun stringValue(): String? = raw.takeIf(quoted::matches)?.let(::unquote)
    }

    private fun List<Entry>.value(table: String, key: String): String? =
        firstOrNull { it.table == table && it.key == key }?.stringValue()

    private fun unquote(text: String): String = when {
        text.startsWith('"') && text.endsWith('"') -> text.removeSurrounding("\"")
            .replace("\\\"", "\"").replace("\\\\", "\\")
        else -> text.removeSurrounding("'")
    }

    // Read table-scoped assignments. Keep quoted '#' characters and multiline runner/rustflags arrays.
    private fun entries(path: Path): List<Entry> {
        val lines = try {
            Files.readAllLines(path)
        } catch (_: IOException) {
            return emptyList()
        }
        return buildList {
            var table = ""
            var index = 0
            while (index < lines.size) {
                val line = uncomment(lines[index++]).trim()
                if (line.startsWith('[') && line.endsWith(']')) {
                    table = line.substring(1, line.lastIndex).trim()
                } else if ('=' in line) {
                    val key = unquote(line.substringBefore('=').trim())
                    val raw = buildString {
                        append(line.substringAfter('=').trim())
                        if (startsWith("[")) {
                            while (!endsWith("]") && index < lines.size) {
                                append(' ').append(uncomment(lines[index++]).trim())
                            }
                        }
                    }
                    add(Entry(table, key, raw))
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
