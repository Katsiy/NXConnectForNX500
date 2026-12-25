import org.gradle.internal.os.OperatingSystem
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // iOS targets are gated on macOS hosts so Windows builds stay clean.
    if (OperatingSystem.current().isMacOsX) {
        val xcf = XCFramework("NXCore")
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            target.binaries.framework {
                baseName = "NXCore"
                isStatic = true
                xcf.add(this)
            }
        }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(libs.kotlinx.coroutines.core)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        // Shared intermediate source set for JVM Desktop + Android so JVM transport code
        // (HttpURLConnection, JSch, Telnet, Executors) is compiled once without duplication.
        val jvmCommonMain by creating {
            dependsOn(commonMain)
            dependencies {
                api(libs.jsch)
                api(libs.bcprov)
            }
        }
        val jvmMain by getting {
            dependsOn(jvmCommonMain)
        }
        val androidMain by getting {
            dependsOn(jvmCommonMain)
        }

        val jvmTest by getting {
            kotlin.srcDir("src/testSupport/kotlin")
            dependencies {
                implementation(libs.junit)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.sshd.core)
                implementation(libs.eddsa)
                implementation(libs.slf4j.nop)
            }
        }
    }
}

android {
    namespace = "com.nxwa.nxconnect.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
