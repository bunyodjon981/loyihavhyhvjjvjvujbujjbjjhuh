import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.compose") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    id("org.jetbrains.compose") version "1.10.3"
}

group = "com.example.desktop"
version = "1.0.0"

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("dev.onvoid.webrtc:webrtc-java:1.0.2")
    val osName = System.getProperty("os.name").lowercase()
    val osArch = System.getProperty("os.arch").lowercase()
    val webrtcClassifier = when {
        osName.contains("win") && (osArch.contains("aarch64") || osArch.contains("arm64")) -> "windows-aarch64"
        osName.contains("win") -> "windows-x86_64"
        osName.contains("mac") && (osArch.contains("aarch64") || osArch.contains("arm64")) -> "macos-aarch64"
        osName.contains("mac") -> "macos-x86_64"
        osArch.contains("aarch64") || osArch.contains("arm64") -> "linux-aarch64"
        else -> "linux-x86_64"
    }
    implementation("dev.onvoid.webrtc:webrtc-java:1.0.2:$webrtcClassifier")
}

compose.desktop {
    application {
        mainClass = "com.example.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Exe)
            packageName = "Aloqa"
            packageVersion = "1.0.0"
            vendor = "Aloqa"
            description = "Aloqa - Onlayn ovozli, video qo'ng'iroqlar va xabarlar"
            includeAllModules = true

            windows {
                menu = true
                shortcut = true
                menuGroup = "Aloqa"
                dirChooser = true
                perUserInstall = false
                upgradeUuid = "7a5c8b1e-4d2c-4f3b-9c6a-8e2d1f4a9b0c"
                iconFile.set(project.file("src/main/resources/aloqa.ico"))
            }
        }
    }
}
