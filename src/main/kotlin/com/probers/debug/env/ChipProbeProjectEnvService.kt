package com.probers.debug.env

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.probers.debug.cli.ProbeRsCliService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CancellationException

enum class ChipProbeEnvMode {
    MANUAL_OVERRIDES_DOTENV, MANUAL_ONLY, DOTENV_ONLY, DISABLED
}

interface ChipProbeEnvSyncTarget {
    val targetId: String

    /** Called on the EDT. Pass the current target settings to merge before writing back the result. */
    fun sync(project: Project, merge: (Map<String, String>) -> Map<String, String>)

    companion object {
        val EP_NAME = ExtensionPointName.create<ChipProbeEnvSyncTarget>("io.github.griskzx.chipprobe.envSyncTarget")
    }
}

@JvmSuppressWildcards
data class ChipProbeEnvState(
    var mode: ChipProbeEnvMode = ChipProbeEnvMode.MANUAL_OVERRIDES_DOTENV,
    var dotEnvFilePath: String = "",
    var manualEnvs: Map<String, String> = emptyMap(),
    var showTerminalGuideNotice: Boolean = true,
    var managedKeysByTarget: Map<String, List<String>> = emptyMap(),
    var backedUpValuesByTarget: Map<String, Map<String, String>> = emptyMap()
) {
    internal fun configuredFile(root: File?): File? =
        dotEnvFilePath.trim().takeIf { it.isNotEmpty() }?.let {
            val file = File(it)
            if (file.isAbsolute) file else root?.resolve(it)
        }

    internal fun overlay(root: File?, packageDir: File?): Map<String, String> {
        if (mode == ChipProbeEnvMode.DISABLED) return emptyMap()
        val env = linkedMapOf<String, String>()
        if (mode != ChipProbeEnvMode.MANUAL_ONLY) {
            val defaults = listOfNotNull(root?.resolve(".env"), packageDir?.resolve(".env")).distinct()
            val files = (defaults + listOfNotNull(configuredFile(root))).map { it.absolutePath }
            env.putAll(ProbeRsCliService.loadEnvFiles(files).filterKeys { !it.equals("PATH", ignoreCase = true) })
        }
        if (mode != ChipProbeEnvMode.DOTENV_ONLY) env.putAll(manualEnvs)
        return env.filter { (key, value) -> key.isNotEmpty() && '=' !in key && '\u0000' !in key && '\u0000' !in value }
    }
}

private val SHELL_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

internal data class TargetEnvironmentChange(
    val environment: Map<String, String>,
    val originals: Map<String, String>
)

internal fun mergeTargetEnvironment(
    current: Map<String, String>,
    overlay: Map<String, String>,
    managed: Collection<String>,
    originals: Map<String, String>
): TargetEnvironmentChange {
    val previous = managed.toSet()
    val merged = current.toMutableMap()
    for (key in previous - overlay.keys) {
        val original = originals[key]
        if (original == null) merged.remove(key) else merged[key] = original
    }
    val backups = originals.filterKeys { it in overlay }.toMutableMap()
    for ((key, value) in overlay) {
        if (key !in previous) current[key]?.let { backups[key] = it }
        merged[key] = value
    }
    return TargetEnvironmentChange(merged, backups)
}

@Service(Service.Level.PROJECT)
@State(
    name = "ChipProbeProjectEnvironment",
    storages = [Storage(value = StoragePathMacros.WORKSPACE_FILE, roamingType = RoamingType.DISABLED)]
)
class ChipProbeProjectEnvService(
    private val project: Project,
    scope: CoroutineScope
) : PersistentStateComponent<ChipProbeEnvState>, Disposable {
    private val log = Logger.getInstance(ChipProbeProjectEnvService::class.java)
    @Volatile private var settings = ChipProbeEnvState()
    private data class RefreshRequest(val revision: Long, val modality: ModalityState)
    private val refreshRequests = Channel<RefreshRequest>(Channel.CONFLATED)
    private val guideCallbacks = mutableListOf<(File) -> Unit>()
    @Volatile private var revision = 0L
    @Volatile private var disposed = false

    private val root: File? get() = project.basePath?.let(::File)
    val guideFile: File? get() = root?.resolve(".idea/chipprobe/terminal-env-guide.md")
    val mode: ChipProbeEnvMode get() = settings.mode
    val dotEnvFilePath: String get() = settings.dotEnvFilePath
    val manualEnvs: Map<String, String> get() = settings.manualEnvs.toMap()
    val showTerminalGuideNotice: Boolean get() = settings.showTerminalGuideNotice

    init {
        scope.launch(Dispatchers.IO) {
            for (request in refreshRequests) {
                val snapshot = settings
                val env = snapshot.overlay(root, null)
                if (request.revision != revision || disposed) continue
                val guide = try {
                    root?.let { writeTerminalGuide(it, env, snapshot.mode) }
                } catch (_: IOException) {
                    log.warn("Could not write the ChipProbe terminal environment guide")
                    null
                }
                ApplicationManager.getApplication().invokeLater({
                    if (disposed || project.isDisposed || request.revision != revision) return@invokeLater
                    syncTargets(env)
                    val callbacks = synchronized(this@ChipProbeProjectEnvService) {
                        if (request.revision == revision) guideCallbacks.toList().also { guideCallbacks.clear() } else emptyList()
                    }
                    if (guide != null) callbacks.forEach { it(guide) }
                }, request.modality)
            }
        }
    }

    override fun getState(): ChipProbeEnvState = settings.copy()

    @Synchronized
    override fun loadState(state: ChipProbeEnvState) {
        settings = state.copy()
        refresh()
    }

    fun isIgnoringDotEnv(): Boolean = mode == ChipProbeEnvMode.MANUAL_ONLY

    fun resolveIdeOverlay(workspaceRoot: File? = null, packageDir: File? = null): Map<String, String> =
        settings.overlay(workspaceRoot ?: root, packageDir)

    @Synchronized
    fun updateConfiguration(
        mode: ChipProbeEnvMode,
        dotEnvFilePath: String,
        manualEnvs: Map<String, String>,
        showTerminalGuideNotice: Boolean = this.showTerminalGuideNotice
    ) {
        settings = settings.copy(
            mode = mode, dotEnvFilePath = dotEnvFilePath, manualEnvs = manualEnvs.toMap(),
            showTerminalGuideNotice = showTerminalGuideNotice
        )
        refresh()
    }

    /** Coalesce saves and terminal starts. Guide callbacks run on the EDT after the latest refresh. */
    @Synchronized
    fun refresh(onReady: ((File) -> Unit)? = null) {
        if (disposed) return
        if (onReady != null) guideCallbacks.add(onReady)
        refreshRequests.trySend(RefreshRequest(++revision, ModalityState.defaultModalityState()))
    }

    internal fun filesChanged(events: List<VFileEvent>) {
        val snapshot = settings
        if (snapshot.mode == ChipProbeEnvMode.MANUAL_ONLY || snapshot.mode == ChipProbeEnvMode.DISABLED) return
        val projectRoot = root ?: return
        val configured = snapshot.configuredFile(projectRoot)
        if (events.any { it.affectsEnvironment(projectRoot, configured) }) refresh()
    }

    private fun syncTargets(env: Map<String, String>) {
        for (target in ChipProbeEnvSyncTarget.EP_NAME.extensionList) {
            val id = target.targetId
            val snapshot = settings
            var change: TargetEnvironmentChange? = null
            try {
                target.sync(project) { current ->
                    mergeTargetEnvironment(
                        current, env, snapshot.managedKeysByTarget[id].orEmpty(), snapshot.backedUpValuesByTarget[id].orEmpty()
                    ).also { change = it }.environment
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log.warn("Could not synchronize ChipProbe project environment with target $id")
                continue
            }
            // Only claim keys after the optional plugin has accepted the new settings.
            val applied = change ?: continue
            synchronized(this) {
                val latest = settings
                val keys = latest.managedKeysByTarget.toMutableMap()
                val backups = latest.backedUpValuesByTarget.toMutableMap()
                if (env.isEmpty()) keys.remove(id) else keys[id] = env.keys.toList()
                if (applied.originals.isEmpty()) backups.remove(id) else backups[id] = applied.originals
                settings = latest.copy(managedKeysByTarget = keys, backedUpValuesByTarget = backups)
            }
        }
    }

    @Synchronized
    override fun dispose() {
        disposed = true
        guideCallbacks.clear()
        refreshRequests.close()
    }
}

private fun VFileEvent.affectsEnvironment(projectRoot: File, configured: File?): Boolean {
    fun watches(path: String): Boolean {
        if (!path.endsWith("/.env") && !path.substringAfterLast('/').equals(configured?.name, ignoreCase = true)) return false
        return try {
            val changed = Path.of(path).normalize()
            (changed.fileName?.toString() == ".env" && changed.startsWith(projectRoot.toPath().normalize())) ||
                (configured != null && changed == configured.toPath().normalize())
        } catch (_: InvalidPathException) {
            false
        }
    }
    return when (this) {
        is VFileMoveEvent -> watches(oldPath) || watches(newPath)
        is VFilePropertyChangeEvent -> watches(oldPath) || watches(newPath)
        else -> watches(path)
    }
}

class ChipProbeEnvStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.getService(ChipProbeProjectEnvService::class.java).refresh()
    }
}

/** Registered on the project bus for VirtualFileManager.VFS_CHANGES. Startup reads any earlier changes. */
class ChipProbeEnvFileListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        project.getServiceIfCreated(ChipProbeProjectEnvService::class.java)?.filesChanged(events)
    }
}

internal fun writeTerminalGuide(projectRoot: File, env: Map<String, String>, mode: ChipProbeEnvMode): File {
    var directory = projectRoot.toPath()
    for (name in listOf(".idea", "chipprobe")) {
        directory = directory.resolve(name)
        try {
            Files.createDirectory(directory)
        } catch (e: FileAlreadyExistsException) {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw e
        }
    }
    val entries = env.filterKeys(SHELL_NAME::matches).toSortedMap()
    val script = buildString {
        appendLine("# Source this file in a POSIX shell.")
        for ((key, value) in entries) {
            append("export ").append(key).append("='").append(value.replace("'", "'\\''")).appendLine("'")
        }
    }
    val modeSummary = when (mode) {
        ChipProbeEnvMode.MANUAL_OVERRIDES_DOTENV -> "合并使用（插件手动输入 > .env 文件）"
        ChipProbeEnvMode.MANUAL_ONLY -> "仅使用插件手动输入（.env 文件已忽略）"
        ChipProbeEnvMode.DOTENV_ONLY -> "仅使用 .env 文件"
        ChipProbeEnvMode.DISABLED -> "已关闭全局环境变量同步"
    }
    val guide = buildString {
        appendLine("# ChipProbe 终端与 IDE 环境变量说明")
        appendLine()
        appendLine("- **当前生效模式**: $modeSummary")
        appendLine()
        if (mode == ChipProbeEnvMode.DISABLED) {
            appendLine("当前已关闭 IDE 全局环境变量同步。可在 `设置 (Settings) -> 工具 (Tools) -> ChipProbe Debugger` 中重新开启。")
        } else {
            appendLine("## 1. 环境变量统一与覆盖规则")
            appendLine("- 新打开的 **IDE 终端 (Terminal)**、**Rust 工程构建**、**External Linters (check/clippy)**、**Rustfmt** 与 **ChipProbe 编译/调试** 均已自动追加以下环境变量，原有系统与 IDE 变量保持不变。")
            appendLine("- **在当前终端临时修改变量**: 直接在终端手动输入 `export 变量名=\"新值\"` 即可覆盖当前会话中的值。")
            appendLine("- **在已打开的终端热重载最新 `.env` / 插件配置**: 在工程根目录执行以下命令即可立即生效：")
            appendLine()
            appendLine("```sh")
            appendLine(". ./.idea/chipprobe/chipprobe-env.sh")
            appendLine("```")
            appendLine()
            appendLine("- **切换策略**: 可在 `Settings -> Tools -> ChipProbe Debugger` 中随时切换「手动输入 > .env」、「仅手动输入（.env 无效）」或「仅使用 .env 文件」。")
            appendLine()
            appendLine("## 2. 当前已同步的变量名列表（出于安全考虑隐藏具体值）")
            appendLine()
            if (env.isEmpty()) appendLine("当前暂无已配置的环境变量（可在工程根目录创建 `.env` 或在插件设置中手动添加）。")
            else {
                for (key in entries.keys) append("- `").append(key).appendLine("`")
                if (entries.size < env.size) appendLine("- 另有部分变量名不符合 POSIX Shell 标识符规范，仅对 IDE 进程生效。")
            }
        }
    }
    writePrivateFile(directory.resolve("chipprobe-env.sh"), script)
    val guidePath = directory.resolve("terminal-env-guide.md")
    writePrivateFile(guidePath, guide)
    return guidePath.toFile()
}

private fun writePrivateFile(path: Path, content: String) {
    val directory = path.parent
    val privateMode = PosixFilePermissions.fromString("rw-------")
    val posix = Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null
    val bytes = content.toByteArray(Charsets.UTF_8)
    if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == bytes.size.toLong() &&
        (!posix || Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == privateMode) &&
        Files.readAllBytes(path).contentEquals(bytes)
    ) return
    val tmp = if (posix) {
        Files.createTempFile(directory, ".chipprobe-", ".tmp", PosixFilePermissions.asFileAttribute(privateMode))
    } else Files.createTempFile(directory, ".chipprobe-", ".tmp")
    try {
        Files.write(tmp, bytes)
        try {
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, path, REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tmp)
    }
}
