package com.probers.debug.cli

import com.probers.debug.i18n.ChipProbeBundle.message
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.util.io.HttpRequests
import com.probers.debug.model.ProbeRsToolchainMode
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

@Service(Service.Level.APP)
@State(name = "ChipProbeGlobalToolchain", storages = [Storage("chipprobe-toolchain.xml")])
class ProbeRsToolchainSettings : PersistentStateComponent<ProbeRsToolchainSettings.StateData> {

    class StateData {
        var mode: String = ProbeRsToolchainMode.AUTO_OR_MANAGED.name
        var managedExecutablePath: String = ""
        var customExecutablePath: String = ""
        var installedVersion: String = ""
    }

    private var state = StateData()

    override fun getState(): StateData = state

    override fun loadState(state: StateData) {
        this.state = state
    }

    var toolchainMode: ProbeRsToolchainMode
        get() = ProbeRsToolchainMode.fromNameOrDefault(state.mode)
        set(value) {
            state.mode = value.name
        }

    var managedExecutablePath: String
        get() = state.managedExecutablePath
        set(value) {
            state.managedExecutablePath = value
        }

    var customExecutablePath: String
        get() = state.customExecutablePath
        set(value) {
            state.customExecutablePath = value
        }

    var installedVersion: String
        get() = state.installedVersion
        set(value) {
            state.installedVersion = value
        }

    companion object {
        fun getInstanceOrNull(): ProbeRsToolchainSettings? =
            runCatching { ApplicationManager.getApplication()?.getService(ProbeRsToolchainSettings::class.java) }.getOrNull()
    }
}

object ProbeRsToolchainManager {

    const val MANAGED_SENTINEL = "@ide-managed"

    data class PlatformArchiveSpec(
        val targetTriple: String,
        val archiveFileName: String,
        val isZip: Boolean,
        val binaryName: String
    )

    data class ReleaseAssetInfo(
        val versionTag: String,
        val archiveUrl: String,
        val sha256Url: String?,
        val archiveFileName: String,
        val isZip: Boolean,
        val binaryName: String
    )

    data class InstalledToolchainStatus(
        val resolvedPath: String,
        val exists: Boolean,
        val versionText: String?,
        val sourceLabel: String
    )

    fun managedToolchainsRootDir(): File {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let(::File)
        val candidate = if (home != null && (home.canWrite() || home.exists())) {
            File(home, ".chipprobe/toolchains")
        } else {
            val cfgPath = runCatching { PathManager.getConfigPath() }.getOrNull()
            if (!cfgPath.isNullOrBlank()) File(cfgPath, "chipprobe/toolchains")
            else File(System.getProperty("java.io.tmpdir"), "chipprobe-toolchains")
        }
        return candidate
    }

    fun findLatestManagedBinary(rootDir: File = managedToolchainsRootDir()): File? {
        if (!rootDir.isDirectory) return null
        val isWin = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("win")
        val exeName = if (isWin) "probe-rs.exe" else "probe-rs"
        val candidates = rootDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("probe-rs") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (dir in candidates) {
            val direct = File(dir, exeName)
            if (direct.isFile && (isWin || direct.canExecute())) return direct
            val binSub = File(File(dir, "bin"), exeName)
            if (binSub.isFile && (isWin || binSub.canExecute())) return binSub
        }
        return null
    }

    fun detectHostPlatformSpec(
        osName: String = System.getProperty("os.name", ""),
        osArch: String = System.getProperty("os.arch", "")
    ): PlatformArchiveSpec? {
        val os = osName.lowercase(Locale.ROOT)
        val arch = osArch.lowercase(Locale.ROOT)
        val isArm64 = arch.contains("aarch64") || arch.contains("arm64")
        val isX64 = arch.contains("amd64") || arch.contains("x86_64") || arch == "x64"

        return when {
            os.contains("win") && (isX64 || isArm64) -> PlatformArchiveSpec(
                targetTriple = "x86_64-pc-windows-msvc",
                archiveFileName = "probe-rs-tools-x86_64-pc-windows-msvc.zip",
                isZip = true,
                binaryName = "probe-rs.exe"
            )
            os.contains("mac") || os.contains("darwin") -> {
                val triple = if (isArm64) "aarch64-apple-darwin" else "x86_64-apple-darwin"
                PlatformArchiveSpec(
                    targetTriple = triple,
                    archiveFileName = "probe-rs-tools-$triple.tar.xz",
                    isZip = false,
                    binaryName = "probe-rs"
                )
            }
            os.contains("linux") -> {
                val triple = when {
                    isArm64 -> "aarch64-unknown-linux-gnu"
                    isX64 -> "x86_64-unknown-linux-gnu"
                    else -> return null
                }
                PlatformArchiveSpec(
                    targetTriple = triple,
                    archiveFileName = "probe-rs-tools-$triple.tar.xz",
                    isZip = false,
                    binaryName = "probe-rs"
                )
            }
            else -> null
        }
    }

    /**
     * Resolves the desired `probe-rs` command/path taking into account Run Configuration override
     * and IDE-level `ProbeRsToolchainSettings` (Auto / IDE-Managed / Custom).
     */
    fun selectPreferredExecutableToken(explicitRunConfigValue: String): String {
        val trimmed = explicitRunConfigValue.trim()
        if (trimmed.equals(MANAGED_SENTINEL, ignoreCase = true)) {
            val settings = ProbeRsToolchainSettings.getInstanceOrNull()
            val managed = settings?.managedExecutablePath?.takeIf { it.isNotBlank() && File(it).isFile }
                ?: findLatestManagedBinary()?.absolutePath
            return managed ?: "probe-rs"
        }
        if (trimmed.isNotEmpty() && trimmed != "probe-rs" && trimmed != "probe-rs.exe") {
            return trimmed
        }
        val settings = ProbeRsToolchainSettings.getInstanceOrNull() ?: return trimmed.ifEmpty { "probe-rs" }
        return when (settings.toolchainMode) {
            ProbeRsToolchainMode.CUSTOM_PATH -> {
                settings.customExecutablePath.trim().takeIf { it.isNotEmpty() } ?: "probe-rs"
            }
            ProbeRsToolchainMode.IDE_MANAGED -> {
                val saved = settings.managedExecutablePath.trim().takeIf { it.isNotEmpty() && File(it).isFile }
                saved ?: findLatestManagedBinary()?.absolutePath ?: "probe-rs"
            }
            ProbeRsToolchainMode.AUTO_OR_MANAGED -> "probe-rs"
        }
    }

    fun queryVersion(
        resolvedExecutable: String,
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true
    ): String? {
        val exeFile = File(resolvedExecutable)
        if (!exeFile.isAbsolute && exeFile.parent == null) return null
        if (!exeFile.isFile) return null
        return try {
            val pb = ProcessBuilder(listOf(resolvedExecutable, "--version"))
            val env = ProbeRsCliService.buildEffectiveEnvironment(customEnv, passParentEnvs)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
            val ok = proc.waitFor(4, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                null
            } else if (proc.exitValue() == 0 && out.isNotBlank()) {
                out.lineSequence().firstOrNull()?.trim()
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun inspectStatus(
        explicitValue: String = "",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): InstalledToolchainStatus {
        val resolved = ProbeRsCliService.resolveExecutable(explicitValue.ifBlank { "probe-rs" }, customEnv, passParentEnvs, baseDir)
        val file = File(resolved)
        val exists = file.isAbsolute && file.isFile
        val managedRoot = runCatching { managedToolchainsRootDir().canonicalPath }.getOrNull()
        val canonicalResolved = if (exists) runCatching { file.canonicalPath }.getOrDefault(file.absolutePath) else resolved
        val source = when {
            !exists -> message("tool.missing")
            managedRoot != null && canonicalResolved.startsWith(managedRoot) -> message("tool.managed")
            explicitValue.isNotBlank() && explicitValue != "probe-rs" && explicitValue != MANAGED_SENTINEL -> message("tool.custom")
            else -> message("tool.system")
        }
        val version = if (exists) queryVersion(resolved, customEnv, passParentEnvs) else null
        return InstalledToolchainStatus(
            resolvedPath = resolved,
            exists = exists,
            versionText = version,
            sourceLabel = source
        )
    }

    fun fetchLatestReleaseInfo(
        spec: PlatformArchiveSpec = detectHostPlatformSpec()
            ?: throw IllegalStateException(message("tool.unsupported")),
        indicator: ProgressIndicator? = null
    ): ReleaseAssetInfo {
        indicator?.text = message("tool.query")
        val apiUrl = "https://api.github.com/repos/probe-rs/probe-rs/releases/latest"
        val apiParsed = runCatching {
            val jsonText = HttpRequests.request(apiUrl)
                .productNameAsUserAgent()
                .accept("application/vnd.github+json")
                .connectTimeout(10_000)
                .readTimeout(15_000)
                .readString(indicator)
            parseGitHubReleaseJson(jsonText, spec)
        }.getOrNull()

        if (apiParsed != null) return apiParsed

        // Direct CDN fallback when GitHub REST API is rate-limited (403)
        val directBase = "https://github.com/probe-rs/probe-rs/releases/latest/download"
        return ReleaseAssetInfo(
            versionTag = "latest",
            archiveUrl = "$directBase/${spec.archiveFileName}",
            sha256Url = "$directBase/${spec.archiveFileName}.sha256",
            archiveFileName = spec.archiveFileName,
            isZip = spec.isZip,
            binaryName = spec.binaryName
        )
    }

    internal fun parseGitHubReleaseJson(jsonText: String, spec: PlatformArchiveSpec): ReleaseAssetInfo? {
        val root = JsonParser.parseString(jsonText).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val tag = root.get("tag_name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return null
        val assets = root.getAsJsonArray("assets") ?: return null
        var archiveUrl: String? = null
        var shaUrl: String? = null
        for (el in assets) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val url = obj.get("browser_download_url")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (name == spec.archiveFileName) archiveUrl = url
            if (name == "${spec.archiveFileName}.sha256") shaUrl = url
        }
        val finalArchiveUrl = archiveUrl ?: return null
        return ReleaseAssetInfo(
            versionTag = tag,
            archiveUrl = finalArchiveUrl,
            sha256Url = shaUrl,
            archiveFileName = spec.archiveFileName,
            isZip = spec.isZip,
            binaryName = spec.binaryName
        )
    }

    /**
     * Downloads, verifies SHA-256, extracts, and registers the official `probe-rs` binary in IDE-managed storage.
     */
    fun downloadAndInstallLatest(
        indicator: ProgressIndicator? = null,
        installRootDir: File = managedToolchainsRootDir()
    ): InstalledToolchainStatus {
        val spec = detectHostPlatformSpec()
            ?: throw IllegalStateException(message("tool.no.archive", System.getProperty("os.name"), System.getProperty("os.arch")))

        val release = fetchLatestReleaseInfo(spec, indicator)
        installRootDir.mkdirs()

        val tempDir = File(installRootDir, ".download-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val archiveFile = File(tempDir, release.archiveFileName)
            indicator?.text = message("tool.download", release.archiveFileName, release.versionTag)
            HttpRequests.request(release.archiveUrl)
                .productNameAsUserAgent()
                .connectTimeout(15_000)
                .readTimeout(120_000)
                .saveToFile(archiveFile, indicator)

            if (!archiveFile.isFile || archiveFile.length() < 1024L) {
                throw IllegalStateException(message("tool.archive.invalid", archiveFile.name))
            }

            if (!release.sha256Url.isNullOrBlank()) {
                indicator?.text = message("tool.hash.check")
                val expectedSha = runCatching {
                    HttpRequests.request(release.sha256Url)
                        .productNameAsUserAgent()
                        .connectTimeout(10_000)
                        .readTimeout(15_000)
                        .readString(indicator)
                        .trim()
                        .split(Regex("\\s+"))
                        .firstOrNull()
                        ?.lowercase(Locale.ROOT)
                }.getOrNull()
                if (!expectedSha.isNullOrBlank() && expectedSha.matches(Regex("[0-9a-f]{64}"))) {
                    val actualSha = computeSha256Hex(archiveFile)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        throw SecurityException(message("tool.hash.invalid", expectedSha, actualSha))
                    }
                }
            }

            indicator?.text = message("tool.extract")
            val extractDir = File(tempDir, "extracted").apply { mkdirs() }
            if (release.isZip) {
                extractZipArchive(archiveFile, extractDir)
            } else {
                extractTarXzArchive(archiveFile, extractDir)
            }

            val extractedBin = extractDir.walkTopDown()
                .firstOrNull { it.isFile && it.name.equals(release.binaryName, ignoreCase = release.isZip) }
                ?: throw IllegalStateException(message("tool.missing.binary", release.binaryName))

            if (!release.isZip) {
                extractedBin.setExecutable(true, false)
            }

            val detectedVer = queryVersion(extractedBin.absolutePath)
            val safeTag = release.versionTag.takeIf { it != "latest" }
                ?: detectedVer?.split(Regex("\\s+"))?.getOrNull(1)?.let { "v$it" }
                ?: "installed"
            val targetDir = File(installRootDir, "probe-rs-${safeTag.replace(Regex("[^A-Za-z0-9._-]"), "_")}").apply { mkdirs() }

            // Copy all extracted binaries (probe-rs, cargo-flash, cargo-embed if bundled)
            val sourceBinParent = extractedBin.parentFile
            for (sibling in sourceBinParent.listFiles().orEmpty()) {
                if (sibling.isFile) {
                    val dest = File(targetDir, sibling.name)
                    sibling.copyTo(dest, overwrite = true)
                    if (!release.isZip) {
                        dest.setExecutable(true, false)
                    }
                }
            }

            val finalBinary = File(targetDir, release.binaryName)
            if (!finalBinary.isFile) {
                throw IllegalStateException(message("tool.install.failed", finalBinary.absolutePath))
            }

            val finalVersion = queryVersion(finalBinary.absolutePath)
                ?: throw IllegalStateException(message("tool.version.failed"))

            ProbeRsToolchainSettings.getInstanceOrNull()?.apply {
                managedExecutablePath = finalBinary.absolutePath
                installedVersion = finalVersion
                toolchainMode = ProbeRsToolchainMode.IDE_MANAGED
            }

            return InstalledToolchainStatus(
                resolvedPath = finalBinary.absolutePath,
                exists = true,
                versionText = finalVersion,
                sourceLabel = message("tool.managed")
            )
        } finally {
            runCatching { tempDir.deleteRecursively() }
        }
    }

    internal fun computeSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun extractZipArchive(zipFile: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(destDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalDest)) {
                    throw SecurityException(message("tool.unsafe.path", entry.name))
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).buffered().use { out ->
                        zis.copyTo(out)
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun extractTarXzArchive(tarFile: File, destDir: File) {
        val pb = ProcessBuilder("tar", "-xJf", tarFile.absolutePath, "-C", destDir.absolutePath)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val finished = proc.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw IllegalStateException(message("tool.extract.timeout", tarFile.name))
        }
        if (proc.exitValue() != 0) {
            throw IllegalStateException(message("tool.extract.failed", proc.exitValue(), output.trim()))
        }
    }
}
