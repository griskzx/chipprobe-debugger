import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

val localIde = listOfNotNull(
    providers.environmentVariable("LOCAL_IDE_PATH").orNull?.let(::File),
    providers.gradleProperty("localIdePath").orNull?.let(::File),
    System.getProperty("user.home")?.let { File(it, ".local/share/JetBrains/Toolbox/apps/rustrover") }
).firstOrNull { it.isDirectory }

dependencies {
    testImplementation(libs.junit)

    intellijPlatform {
        localIde?.let { local(it) } ?: rustRover("2026.3.1")

        pluginVerifier()
        testFramework(TestFrameworkType.Platform)
        bundledPlugin("org.jetbrains.plugins.terminal")
        bundledPlugin("com.jetbrains.rust")
        bundledModule("intellij.platform.buildView")
        bundledModule("intellij.platform.debugger")
        bundledModule("intellij.platform.debugger.impl")
        bundledModule("intellij.platform.debugger.impl.ui")
        bundledModule("intellij.platform.debugger.impl.shared")
    }
}

intellijPlatform {
    // The index packaging tasks also need to skip their inputs when the generator is excluded.
    if (gradle.startParameter.excludedTaskNames.any { it.removePrefix(":") == "buildSearchableOptions" }) {
        buildSearchableOptions.set(false)
    }

    pluginConfiguration {
        id = "io.github.griskzx.chipprobe"
        name = "ChipProbe Debugger"
        version = project.version.toString()
        // Keep the versioned release history authored in plugin.xml.
        changeNotes.unsetConvention()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        failureLevel = listOf(
            FailureLevel.COMPATIBILITY_PROBLEMS,
            FailureLevel.OVERRIDE_ONLY_API_USAGES,
            FailureLevel.INTERNAL_API_USAGES,
            FailureLevel.EXPERIMENTAL_API_USAGES,
            FailureLevel.SCHEDULED_FOR_REMOVAL_API_USAGES,
            FailureLevel.DEPRECATED_API_USAGES
        )
        providers.gradleProperty("pluginVerifierCli").orNull?.let { cliPath.set(file(it)) }
        ides {
            val paths = providers.gradleProperty("verificationIdePaths").orNull
            if (paths != null) {
                paths.split(File.pathSeparatorChar).forEach { local(file(it)) }
            } else {
                localIde?.let { local(it) } ?: current()
            }
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}
