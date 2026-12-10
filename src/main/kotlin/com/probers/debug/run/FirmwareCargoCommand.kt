package com.probers.debug.run

import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.i18n.ChipProbeBundle.message

/** Editable Cargo syntax. Tool-owned output formatting is added only when the process starts. */
internal object FirmwareCargoCommand {
    fun arguments(command: String): List<String> {
        if (command.isBlank()) return emptyList()
        val words = ParametersListUtil.parse(command)
        val start = if (words.firstOrNull() == "cargo") 1 else 0
        val subcommand = words.getOrNull(start)
        if (subcommand == "run") throw IllegalArgumentException(message("cargo.command.run.invalid"))
        require(subcommand == "build") { message("cargo.command.invalid") }
        return words.drop(start + 1)
    }

    fun fromLegacy(bin: String, target: String, extraArgs: String): String {
        val args = ParametersListUtil.parse(extraArgs)
        val all = buildList {
            if (bin.isNotBlank() && args.none { it == "--bin" || it.startsWith("--bin=") }) addAll(listOf("--bin", bin))
            if (target.isNotBlank() && args.none { it == "--target" || it.startsWith("--target=") }) addAll(listOf("--target", target))
            addAll(args)
        }
        return if (all.isEmpty()) "" else ParametersListUtil.join(listOf("build") + all)
    }

    fun discovered(pkg: String, bin: String, target: String?, features: List<String>): String =
        ParametersListUtil.join(buildList {
            add("build")
            addAll(listOf("--package", pkg, "--bin", bin))
            if (!target.isNullOrBlank()) addAll(listOf("--target", target))
            if (features.isNotEmpty()) addAll(listOf("--features", features.joinToString(",")))
        })

    fun withoutOptions(args: List<String>, vararg names: String): List<String> = buildList {
        var index = 0
        while (index < args.size) {
            val arg = args[index++]
            when {
                arg in names -> if (index < args.size && !args[index].startsWith("-")) index++
                names.none { arg.startsWith("$it=") } -> add(arg)
            }
        }
    }
}
