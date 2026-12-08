import org.spotube.PluginAbility
import org.spotube.PluginCapability
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.zipline.gradle.plugin)
    alias(libs.plugins.spotubeGradle)
}

spotubePlugin {
    // LessTube: kipavy's Lossless Sources merged with Spotube's NewPipe YouTube source.
    // name + author form the plugin id, so this never replaces kipavy's own plugin.
    name = "LessTube"
    version = "0.1.2"
    // 0.2.0 is the host API that exposes NewPipe (Spotube 6.1.0+).
    apiVersion = "0.2.0"
    description = "Lossless FLAC first (Monochrome, hifi-api), YouTube via Spotube's NewPipe when no " +
        "lossless source can play the track. Set Playback > streaming format to FLAC."
    author = "sourosimbiswas-archstat (built on kipavy and Spotube)"
    contact = "https://github.com/sourosimbiswas-archstat/spotube-plugin-lesstube/issues"
    repository = "https://github.com/sourosimbiswas-archstat/spotube-plugin-lesstube"
    bugs = "https://github.com/sourosimbiswas-archstat/spotube-plugin-lesstube/issues"
    capabilities = listOf(
        PluginCapability.NETWORK_REQUESTS,
        PluginCapability.PERSISTENT_STORAGE,
        PluginCapability.NEWPIPE,
    )
    abilities = listOf(PluginAbility.AUDIO)
    // No login, so no WebView cookies to read.
    cookieDomains = emptyList()
    // The YouTube module is ported from Spotube (AGPL-3.0); kipavy's MIT code allows relicensing.
    license = "AGPL-3.0-or-later"
}

kotlin {
    applyDefaultHierarchyTemplate()

    js {
        browser()
        binaries.executable()
    }

    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            api(libs.zipline.core)
            implementation(libs.spotube.plugin.interfaces)
            implementation(libs.semver)
        }

        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

zipline {
    mainFunction.set("io.github.kipavy.lossless_sources.main")
}

plugins.withType<YarnPlugin> {
    the<YarnRootExtension>().yarnLockAutoReplace = true
}
