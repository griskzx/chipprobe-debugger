import org.jetbrains.intellij.platform.gradle.TestFrameworkType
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
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    testImplementation(libs.junit)

    intellijPlatform {
        val localIde = providers.gradleProperty("localIdePath")
            .orElse(providers.environmentVariable("LOCAL_IDE_PATH"))
            .orNull?.let { File(it) }
        if (localIde != null && localIde.exists()) {
            local(localIde)
        } else {
            rustRover("2026.3.1")
        }

        testFramework(TestFrameworkType.Platform)
        bundledModule("intellij.platform.buildView")
        bundledModule("intellij.platform.debugger")
        bundledModule("intellij.platform.debugger.impl")
        bundledModule("intellij.platform.debugger.impl.ui")
        bundledModule("intellij.platform.debugger.impl.shared")
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.griskzx.chipprobe"
        name = "ChipProbe Debugger"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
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
