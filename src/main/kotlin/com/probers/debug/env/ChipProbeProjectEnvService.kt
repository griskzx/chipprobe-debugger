package com.probers.debug.env

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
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
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.ChipProbeProjectActivation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    var dotEnvFilePath: String = "",
    var manualEnvs: Map<String, String> = emptyMap(),
    var showTerminalGuideNotice: Boolean = true,
    var managedKeysByTarget: Map<String, List<String>> = emptyMap(),
    var backedUpValuesByTarget: Map<String, Map<String, String>> = emptyMap()
) {
    internal fun envFiles(root: File?, packageDir: File?, discoverWorkspace: Boolean = true): List<File> {
        val projectDir = root?.normalizedPath()
        val member = packageDir?.normalizedPath() ?: projectDir
        val workspace = if (discoverWorkspace) member?.let(CargoEmbeddedDetector::workspaceRootFor) else null
        // The IDE can open a workspace, a directory containing it, or an individual member.
        val roots = if (workspace != null && projectDir?.startsWith(workspace) == true) {
            listOfNotNull(workspace, projectDir, member)
        } else listOfNotNull(projectDir, workspace, member)
        val extra = dotEnvFilePath.trim().takeIf(String::isNotEmpty)?.let(::File)?.let { file ->
            (if (file.isAbsolute) file else projectDir?.toFile()?.resolve(file))?.normalizedPath()
        }
        return (roots.distinct().map { it.resolve(".env") } + listOfNotNull(extra)).map(Path::toFile)
    }

    internal fun overlay(files: List<File>): Map<String, String> {
        val fromFiles = ProbeRsCliService.loadEnvFiles(files.map { it.absolutePath })
            .filterKeys { !it.equals("PATH", ignoreCase = true) }
        return (fromFiles + manualEnvs).filter { (key, value) ->
            key.isNotEmpty() && '=' !in key && '\u0000' !in key && '\u0000' !in value
        }
    }
}

private fun File.normalizedPath(): Path? = try {
    toPath().toAbsolutePath().normalize()
} catch (_: InvalidPathException) {
    null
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
    private data class RefreshRequest(val revision: Long, val modality: ModalityState, val requireGuide: Boolean = false)
    private val refreshRequests = Channel<RefreshRequest>(Channel.CONFLATED)
    private val guideRequests = Channel<Pair<RefreshRequest, Map<String, String>>>(Channel.CONFLATED)
    private val firstSync = CompletableDeferred<Unit>()
    private val guideCallbacks = mutableListOf<(File) -> Unit>()
    @Volatile private var watchedFiles: Set<Path> = emptySet()
    @Volatile private var revision = 0L
    @Volatile private var disposed = false

    private val root: File? get() = project.basePath?.let(::File)
    val guideFile: File? get() = root?.resolve(".idea/chipprobe/terminal-env-guide.md")
    val dotEnvFilePath: String get() = settings.dotEnvFilePath
    val manualEnvs: Map<String, String> get() = settings.manualEnvs.toMap()
    val showTerminalGuideNotice: Boolean get() = settings.showTerminalGuideNotice

    init {
        scope.launch(Dispatchers.IO) {
            for (request in refreshRequests) syncEnvironment(request)
        }
        scope.launch(Dispatchers.IO) {
            for ((request, env) in guideRequests) {
                if (!isCurrent(request)) continue
                val guide = try {
                    root?.takeIf { shouldWriteTerminalGuide(it, env, request.requireGuide) }
                        ?.let { writeTerminalGuide(it, env) }
                } catch (_: IOException) {
                    log.warn("Could not write the ChipProbe terminal environment guide")
                    null
                }
                ApplicationManager.getApplication().invokeLater({
                    if (!isCurrent(request)) return@invokeLater
                    val callbacks = synchronized(this@ChipProbeProjectEnvService) {
                        if (request.revision == revision) guideCallbacks.toList().also { guideCallbacks.clear() } else emptyList()
                    }
                    if (guide != null) callbacks.forEach { it(guide) }
                }, request.modality)
            }
        }
    }

    private fun isCurrent(request: RefreshRequest): Boolean =
        !disposed && !project.isDisposed && request.revision == revision

    /** Read files on IO, then apply settings before any guide or notification work. */
    private suspend fun syncEnvironment(request: RefreshRequest) {
        if (!isCurrent(request)) return
        val snapshot = settings
        val files = snapshot.envFiles(root, null)
        synchronized(this) {
            if (!isCurrent(request)) return
            watchedFiles = files.mapTo(mutableSetOf(), File::toPath)
        }
        val env = snapshot.overlay(files)
        withContext(Dispatchers.EDT + request.modality.asContextElement()) {
            if (!isCurrent(request)) return@withContext
            syncTargets(env)
            firstSync.complete(Unit)
            guideRequests.trySend(request to env)
        }
    }

    internal suspend fun syncAtStartup() {
        val request = synchronized(this) {
            if (disposed || firstSync.isCompleted) return
            newRefreshRequest()
        }
        withContext(Dispatchers.IO) { syncEnvironment(request) }
        // Opening a terminal concurrently can supersede this read. Wait for the winning sync.
        firstSync.await()
    }

    override fun getState(): ChipProbeEnvState = settings.copy()

    @Synchronized
    override fun loadState(state: ChipProbeEnvState) {
        settings = state.copy()
        if (hasExplicitConfigurationOrManagedState()) {
            refresh()
        }
    }

    /** True when the user saved explicit ChipProbe env settings or previous target keys need syncing/cleanup. */
    fun hasExplicitConfigurationOrManagedState(): Boolean {
        val snapshot = settings
        return snapshot.dotEnvFilePath.isNotBlank() ||
            snapshot.manualEnvs.isNotEmpty() ||
            snapshot.managedKeysByTarget.values.any { it.isNotEmpty() }
    }

    fun isIgnoringDotEnv(): Boolean = false

    fun managedKeysForTarget(targetId: String): List<String> = settings.managedKeysByTarget[targetId].orEmpty().toList()

    fun resolveIdeOverlay(workspaceRoot: File? = null, packageDir: File? = null): Map<String, String> {
        val snapshot = settings
        return snapshot.overlay(snapshot.envFiles(workspaceRoot ?: root, packageDir))
    }

    /** Prebuilt firmware can live outside Cargo. All explicit .env and IDE settings still apply. */
    internal fun resolvePrebuiltOverlay(workDir: File): Map<String, String> {
        val snapshot = settings
        return snapshot.overlay(snapshot.envFiles(root, workDir, discoverWorkspace = false))
    }

    @Synchronized
    fun updateConfiguration(
        dotEnvFilePath: String,
        manualEnvs: Map<String, String>,
        showTerminalGuideNotice: Boolean = this.showTerminalGuideNotice
    ) {
        settings = settings.copy(
            dotEnvFilePath = dotEnvFilePath, manualEnvs = manualEnvs.toMap(),
            showTerminalGuideNotice = showTerminalGuideNotice
        )
        if (dotEnvFilePath.isNotBlank() || manualEnvs.isNotEmpty()) {
            ChipProbeProjectActivation.markUserActivated(project)
        }
        refresh()
    }

    /** Coalesce saves and terminal starts. Guide callbacks run on the EDT after the latest refresh. */
    @Synchronized
    fun refresh(requireGuide: Boolean = false, onReady: ((File) -> Unit)? = null) {
        if (disposed) return
        if (onReady != null) guideCallbacks.add(onReady)
        refreshRequests.trySend(newRefreshRequest(requireGuide))
    }

    private fun newRefreshRequest(requireGuide: Boolean = false): RefreshRequest =
        RefreshRequest(++revision, ModalityState.defaultModalityState(), requireGuide)

    internal fun filesChanged(events: List<VFileEvent>) {
        val projectRoot = root ?: return
        val paths = watchedFiles
        if (events.any { it.affectsEnvironment(projectRoot, paths) }) refresh()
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
        guideRequests.close()
        firstSync.cancel()
    }
}

private fun VFileEvent.affectsEnvironment(projectRoot: File, watchedFiles: Set<Path>): Boolean {
    fun watches(path: String): Boolean {
        if (!path.endsWith("/.env") && watchedFiles.none { path.substringAfterLast('/').equals(it.fileName.toString(), ignoreCase = true) }) return false
        return try {
            val changed = Path.of(path).normalize()
            (changed.fileName?.toString() == ".env" && changed.startsWith(projectRoot.toPath().normalize())) ||
                changed in watchedFiles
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
        // Stay completely dormant on non-embedded projects unless the user explicitly opted in.
        val active = withContext(Dispatchers.IO) { ChipProbeProjectActivation.isActiveInBackground(project) }
        if (!active) return
        project.getService(ChipProbeProjectEnvService::class.java).syncAtStartup()
    }
}

/** Registered on the project bus for VirtualFileManager.VFS_CHANGES. Startup reads any earlier changes. */
class ChipProbeEnvFileListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (events.any(::isEmbeddedProjectMarkerEvent)) {
            ChipProbeProjectActivation.invalidateEmbeddedCache(project)
        }
        if (!ChipProbeProjectActivation.isActiveFast(project)) return
        project.getServiceIfCreated(ChipProbeProjectEnvService::class.java)?.filesChanged(events)
    }
}

private fun isEmbeddedProjectMarkerEvent(event: VFileEvent): Boolean {
    fun matches(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return normalized.endsWith("/Cargo.toml") ||
            normalized.endsWith("/.cargo/config.toml") ||
            normalized.endsWith("/.cargo/config") ||
            normalized.endsWith("/Embed.toml")
    }
    return when (event) {
        is VFileMoveEvent -> matches(event.oldPath) || matches(event.newPath)
        is VFilePropertyChangeEvent -> matches(event.oldPath) || matches(event.newPath)
        else -> matches(event.path)
    }
}

/**
 * Decides whether `.idea/chipprobe/` should be written to disk.
 *
 * Avoids polluting projects with an empty `.idea/chipprobe/` directory when no environment
 * variables are active, while still rewriting existing files to wipe previously exported secrets
 * after variables are removed or when the user explicitly opens the guide.
 */
internal fun shouldWriteTerminalGuide(
    projectRoot: File,
    env: Map<String, String>,
    explicitRequest: Boolean = false
): Boolean {
    if (explicitRequest || env.isNotEmpty()) return true
    val dir = projectRoot.toPath().resolve(".idea").resolve("chipprobe")
    return Files.isRegularFile(dir.resolve("chipprobe-env.sh"), NOFOLLOW_LINKS) ||
        Files.isRegularFile(dir.resolve("terminal-env-guide.md"), NOFOLLOW_LINKS)
}

internal fun writeTerminalGuide(projectRoot: File, env: Map<String, String>): File {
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
    val guide = buildString {
        appendLine(message("guide.title"))
        appendLine()
        appendLine(message("guide.precedence"))
        appendLine()
        appendLine(message("guide.targets"))
        appendLine(message("guide.inspect"))
        appendLine()
        appendLine(message("guide.reload"))
        appendLine()
        appendLine("```sh")
        appendLine(". ./.idea/chipprobe/chipprobe-env.sh")
        appendLine("```")
        appendLine()
        appendLine(message("guide.after.remove"))
        appendLine()
        appendLine(message("guide.names"))
        appendLine()
        if (env.isEmpty()) appendLine(message("guide.create"))
        else {
            for (key in entries.keys) append("- `").append(key).appendLine("`")
            if (entries.size < env.size) appendLine(message("guide.identifiers"))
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
