package com.probers.debug.run

import com.probers.debug.project.CargoEmbeddedDetector
import java.io.File
import java.io.IOException
import java.nio.file.Path

/** Cargo selectors after parsing the command line, including overrides supplied in extra arguments. */
internal class CargoBuildSelection(private val workDir: File, private val args: List<String>) {
    private fun values(long: String, short: String? = null): List<String> = buildList {
        args.forEachIndexed { i, arg ->
            when {
                arg == long || arg == short -> args.getOrNull(i + 1)?.let(::add)
                arg.startsWith("$long=") -> add(arg.substringAfter('='))
                short != null && arg.startsWith(short) -> add(arg.removePrefix(short).removePrefix("="))
            }
        }
    }

    val bins = values("--bin").toSet()
    val packages = values("--package", "-p")
    val targets = values("--target").toSet()
    val profile = values("--profile").lastOrNull()?.takeIf { it.isNotBlank() && !it.startsWith('-') }
    val release = args.any { it == "--release" || shortReleaseOption.matches(it) }
    val explicitProfile: String? get() = profile ?: if (release) "release" else null
    val targetDir = values("--target-dir").lastOrNull()
    val manifestDir: Path by lazy {
        val base = workDir.toPath().toAbsolutePath().normalize()
        values("--manifest-path").lastOrNull()?.let { base.resolve(it).normalize().parent }
            ?: generateSequence(base) { it.parent }.firstOrNull { it.resolve("Cargo.toml").toFile().isFile }
            ?: base
    }

    private val memberDirs by lazy { CargoEmbeddedDetector.packageDirectories(manifestDir) }

    fun selectedPackageDir(defaultBin: String): Path? {
        if (packages.isNotEmpty()) return memberDirs.singleOrNull(::matchesPackage)
        val bin = bins.singleOrNull() ?: defaultBin
        return if (bin.isBlank()) manifestDir else CargoEmbeddedDetector.uniquePackageForBuild(manifestDir, bin)
    }

    private fun matchesPackage(dir: Path): Boolean {
        val name = CargoEmbeddedDetector.packageName(dir) ?: return false
        // For normal -p crate / crate@version selectors, resolve the actual member, even for duplicate bin names.
        return packages.any { spec -> spec.substringAfterLast('#').substringBefore('@').substringBefore(':') == name }
    }

    fun artifactMatches(event: ProbeRsCargoBuildRunner.ParsedCargoJsonEvent, expectedTargets: Set<String>): Boolean {
        if (!event.isBinArtifact || event.testArtifact || event.artifactExecutable.isNullOrBlank()) return false
        if (bins.isNotEmpty() && event.artifactTargetName !in bins) return false
        val manifest = event.artifactManifestPath ?: return false
        val owner = workDir.toPath().resolve(manifest).toAbsolutePath().normalize().parent ?: return false
        // Cargo includes implicit path-dependency members even when the manifest's members array
        // omits them. An explicit -p applies to the package of this emitted artifact.
        if (packages.isNotEmpty()) {
            if (!matchesPackage(owner)) return false
        } else if (owner !in memberDirs) return false
        val executable = workDir.resolve(event.artifactExecutable)
        return expectedTargets.isEmpty() || expectedTargets.any { target ->
            // Cargo puts cross-target binaries in <target-dir>/<triple>/<profile>/, including custom target JSON files.
            executable.parentFile?.parentFile?.name == File(target).name.removeSuffix(".json")
        }
    }

    fun expectedTargets(env: Map<String, String>): Set<String> =
        targets.ifEmpty {
            setOfNotNull(env["CARGO_BUILD_TARGET"]?.takeIf(String::isNotBlank)
                ?: CargoEmbeddedDetector.configuredBuildTarget(workDir.toPath().toAbsolutePath().normalize()))
        }

    companion object {
        // Short options can be grouped. A feature value such as -Ftrace must not select release.
        private val shortReleaseOption = Regex("-[vqh]*r.*")
    }
}

/** Only compiler-artifact events emitted by this cargo process can supply a launchable firmware. */
internal class CargoArtifactCollector(private val workDir: File, args: List<String>, env: Map<String, String>) {
    private val selection = CargoBuildSelection(workDir, args)
    private val targets = selection.expectedTargets(env)
    private val executables = linkedSetOf<Pair<String?, File>>()

    val ambiguous: Boolean get() = executables.size > 1

    fun accept(event: ProbeRsCargoBuildRunner.ParsedCargoJsonEvent) {
        val executable = event.artifactExecutable ?: return
        if (selection.artifactMatches(event, targets)) {
            executables.add(event.artifactManifestPath to workDir.resolve(executable).absoluteFile.normalize())
        }
    }

    fun firmware(): File? = executables.singleOrNull()?.second?.takeIf(::isFirmwareElf)

    private fun isFirmwareElf(file: File): Boolean = try {
        file.inputStream().use { input ->
            val header = input.readNBytes(20)
            if (header.size < 20 || String(header, 0, 4, Charsets.US_ASCII) != "\u007fELF") return@use false
            val first = header[18].toInt() and 0xff
            val second = header[19].toInt() and 0xff
            val machine = if (header[5].toInt() == 2) (first shl 8) or second else (second shl 8) or first
            machine != 0 && machine != 3 && machine != 62 // EM_NONE, i386 and x86-64 cannot be probe-rs firmware.
        }
    } catch (_: IOException) {
        false
    }
}
