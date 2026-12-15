package com.probers.debug.xdebug

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.probers.debug.dap.DapStackFrame
import java.io.File

class RustSourceResolver(
    workspace: String,
    workingDirectory: String = workspace,
    private val packageDirectories: () -> List<File> = { emptyList() },
    rustSourceRoot: () -> File? = { null }
) {
    private val workspaceRoot = workspace.takeIf(String::isNotBlank)?.let { File(it).absoluteFile.normalize() }
    private val workingRoot = workingDirectory.takeIf(String::isNotBlank)?.let { File(it).absoluteFile.normalize() }
    private val packages by lazy(packageDirectories)
    private val stdlib by lazy(rustSourceRoot)
    private val remapped = Regex("""^(?:[a-z]:)?/rustc/[^/]+/library/(.+)$""", RegexOption.IGNORE_CASE)

    internal data class Source(val file: File, val user: Boolean)

    internal fun source(frame: DapStackFrame): Source? {
        if (frame.line <= 0) return null
        val raw = frame.source?.path?.takeIf(String::isNotBlank)?.replace('\\', '/') ?: return null
        val normalized = when {
            raw.startsWith("//?/UNC/", true) -> "//" + raw.substring(8)
            else -> raw.removePrefix("//?/")
        }
        if (RustStackPolicy.blocksSource(File(normalized))) return null
        val file = remapped.matchEntire(normalized)?.groupValues?.get(1)?.let { relative ->
            val root = stdlib?.absoluteFile?.normalize() ?: return null
            root.resolve(relative).normalize().takeIf { it.toPath().startsWith(root.toPath()) && it.isFile }
        } ?: resolveFile(normalized)
        return file?.takeUnless(RustStackPolicy::blocksSource)?.let {
            val canonicalPath = it.invariantSeparatorsPath
            val external = RustStackPolicy.isExternalLibrary(normalized) || RustStackPolicy.isExternalLibrary(canonicalPath)
            Source(it, !external &&
                (workspaceRoot?.let { root -> it.toPath().startsWith(root.toPath()) } == true ||
                    packages.any { pkg -> it.toPath().startsWith(pkg.absoluteFile.normalize().toPath()) }))
        }
    }

    private fun resolveFile(path: String): File? {
        val file = File(path)
        if (file.isAbsolute) return file.normalize().takeIf(File::isFile)
        // A Windows drive path cannot be opened on a non-Windows host.
        if (path.length >= 2 && path[1] == ':') return null
        val primary = listOfNotNull(workspaceRoot, workingRoot).distinct()
        primary.firstNotNullOfOrNull { it.resolve(path).normalize().takeIf(File::isFile) }?.let { return it }
        return packages.map { it.absoluteFile.resolve(path).normalize() }.distinct().filter(File::isFile).singleOrNull()
    }

    /** Resolve off the EDT before publishing the suspend context. getSourcePosition only reads the result. */
    internal fun position(frame: DapStackFrame, source: Source): XSourcePosition? {
        val fs = LocalFileSystem.getInstance()
        val file = fs.findFileByIoFile(source.file) ?: fs.refreshAndFindFileByIoFile(source.file) ?: return null
        return XDebuggerUtil.getInstance().createPosition(file, frame.line - 1)
    }

    internal fun displayPath(source: Source): String {
        val root = workspaceRoot?.toPath()
        val path = source.file.toPath()
        return if (root != null && path.startsWith(root)) root.relativize(path).toString().replace('\\', '/')
            else source.file.invariantSeparatorsPath
    }
}
