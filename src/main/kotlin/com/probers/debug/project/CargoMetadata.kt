package com.probers.debug.project

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.probers.debug.cli.ProbeRsCliService
import java.nio.file.Path

/** Cargo package IDs are opaque. Only IDs in workspace_members belong to the workspace. */
internal data class CargoMetadata(
    val root: Path,
    val targetDir: Path,
    val packages: List<Package>
) {
    data class Package(
        val name: String, val directory: Path, val defaultRun: String?,
        val binaries: Map<String, Binary>, val dependencies: List<Dependency>
    )

    data class Binary(val source: Path?, val requiredFeatures: List<String>)
    data class Dependency(val name: String, val features: List<String>)

    companion object {
        fun read(directory: Path): CargoMetadata? {
            val result = ProbeRsCliService.runCommand(
                listOf("cargo", "metadata", "--format-version", "1", "--no-deps"),
                workingDir = directory.toFile(), timeoutSeconds = 12
            )
            return if (result.isSuccess) parse(result.stdout) else null
        }

        internal fun parse(json: String): CargoMetadata? = try {
            val doc = JsonParser.parseString(json).asJsonObject
            require(doc.get("version").asInt == 1)
            val members = doc.getAsJsonArray("workspace_members").map { it.asString }
            val defaults = doc.getAsJsonArray("workspace_default_members")?.map { it.asString }.orEmpty()
            val packages = doc.getAsJsonArray("packages").associateBy { it.asJsonObject.get("id").asString }
            CargoMetadata(
                Path.of(doc.get("workspace_root").asString).normalize(),
                Path.of(doc.get("target_directory").asString).normalize(),
                (defaults.filter { it in members } + members).distinct().map { id ->
                    val pkg = packages.getValue(id).asJsonObject
                    val binaries = buildMap {
                        for (target in pkg.getAsJsonArray("targets")) {
                            val item = target.asJsonObject
                            if ("bin" in item.get("kind").strings()) {
                                val source = item.get("src_path")?.takeUnless { it.isJsonNull }?.asString?.let(Path::of)
                                put(item.get("name").asString, Binary(source, item.get("required-features").strings()))
                            }
                        }
                    }
                    val deps = pkg.getAsJsonArray("dependencies").map { it.asJsonObject }
                        .filter { it.get("kind")?.isJsonNull != false }
                        .map { Dependency(it.get("name").asString, it.get("features").strings()) }
                    Package(pkg.get("name").asString, Path.of(pkg.get("manifest_path").asString).normalize().parent,
                        pkg.get("default_run")?.takeUnless { it.isJsonNull }?.asString, binaries, deps)
                }
            )
        } catch (_: RuntimeException) {
            // Partial output, an unknown schema or a non-Cargo executable: use the TOML fallback.
            null
        }

        private fun JsonElement?.strings(): List<String> = this?.asJsonArray?.map { it.asString }.orEmpty()
    }
}
