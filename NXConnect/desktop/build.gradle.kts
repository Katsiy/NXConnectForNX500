import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(libs.kotlinx.coroutines.swing)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.core)
}

sourceSets["main"].resources.srcDir(rootProject.file("app/src/main/assets"))

tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

compose.desktop {
    application {
        mainClass = "com.nxwa.nxconnect.desktop.MainKt"
        jvmArgs(
            "-Xms48m",
            "-Xmx768m",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=25",
            "-XX:G1PeriodicGCInterval=15000",
            "-XX:+UseStringDeduplication",
            "-Dsun.java2d.d3d=false",
        )

        nativeDistributions {
            // Portable app-image via `:desktop:packagePortable` needs zero WiX / zero internet.
            // Pass `-PwithWix=true` on CI / machines with WiX or GitHub TLS to build MSI/EXE installers.
            if (project.findProperty("withWix")?.toString()?.toBoolean() == true) {
                targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            }
            packageName = "NXConnect Desktop"
            packageVersion = "1.2.0"
            vendor = "nxwa"
            description = "Samsung NX500 photo transfer, tethered hot-folder & remote control for Windows"
            modules("java.desktop", "java.prefs", "java.logging", "java.naming", "jdk.crypto.mscapi")

            windows {
                iconFile.set(project.file("src/main/resources/app_icon.ico"))
                menuGroup = "NXConnect"
                perUserInstall = true
                shortcut = true
                dirChooser = true
                upgradeUuid = "8f2a7c4e-6d91-4b5e-9a3f-1c7e5d204b12"
            }
        }
    }
}

// Offline portable Windows app-image using local JDK `jpackage` + Compose's trimmed runtime image.
// Bypasses CMP 1.7.3's unconditional `:downloadWix` task dependency on Windows.
tasks.register("packagePortable") {
    group = "compose desktop"
    description = "Builds a portable Windows app-image using local jpackage (no WiX required)."
    dependsOn("jar", "createRuntimeImage")
    doLast {
        val outDir = layout.buildDirectory.dir("portable").get().asFile
        val inputDir = layout.buildDirectory.dir("portable-input").get().asFile
        val runtimeDir = layout.buildDirectory.dir("compose/tmp/main/runtime").get().asFile
        val mainJar = tasks.named<Jar>("jar").get().archiveFile.get().asFile

        delete(outDir, inputDir)
        inputDir.mkdirs()
        outDir.mkdirs()

        // Copy main jar + runtime dependencies (deduplicated by filename)
        copy {
            from(mainJar)
            from(configurations.getByName("runtimeClasspath"))
            into(inputDir)
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }

        val jpackageExe = File(System.getProperty("java.home"), "bin/jpackage.exe")
            .takeIf { it.exists() }
            ?: File(System.getProperty("java.home"), "bin/jpackage")

        val iconFile = project.file("src/main/resources/app_icon.ico")
        val args = listOf(
            jpackageExe.absolutePath,
            "--type", "app-image",
            "--name", "NXConnect Desktop",
            "--app-version", "1.2.0",
            "--vendor", "nxwa",
            "--icon", iconFile.absolutePath,
            "--input", inputDir.absolutePath,
            "--dest", outDir.absolutePath,
            "--main-jar", mainJar.name,
            "--main-class", "com.nxwa.nxconnect.desktop.MainKt",
            "--runtime-image", runtimeDir.absolutePath,
            "--java-options", "-Xms48m",
            "--java-options", "-Xmx768m",
            "--java-options", "-XX:MinHeapFreeRatio=10",
            "--java-options", "-XX:MaxHeapFreeRatio=25",
            "--java-options", "-XX:G1PeriodicGCInterval=15000",
            "--java-options", "-XX:+UseStringDeduplication",
            "--java-options", "-Dsun.java2d.d3d=false",
        )
        val result = ProcessBuilder(args).inheritIO().start().waitFor()
        if (result != 0) {
            throw GradleException("jpackage exited with code $result")
        }
    }
}
