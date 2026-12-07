import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.vanniktechMavenPublish)
}

group = "zone.ien.navite"
version = libs.versions.lib.version.name.get()

kotlin {
    jvmToolchain(17)

    jvm()
    macosArm64()

    android {
        namespace = "zone.ien.navite"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()

        withJava() // enable java compilation support
        withHostTest {}
        withDeviceTest {}

        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }

    iosArm64()
    iosSimulatorArm64 {
        binaries.withType<org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable> {
            linkerOpts("-sectcreate", "__TEXT", "__info_plist", file("src/iosTest/Info.plist").absolutePath)
        }
    }

    // `js` and `wasmJs` share the `webMain` / `webTest` source sets.
    // Browser only: Compose UI's Skiko runtime cannot load in Node.js.
    // `binaries.executable()` bundles the tests with webpack so the Skiko runtime can load
    // (checked by the Compose plugin, see CMP-4906).
    js {
        browser()
        binaries.executable()
    }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    sourceSets {
        macosArm64Main {
            kotlin.srcDir("src/jvmMain/kotlin")
        }

        commonMain.dependencies {
            // Public API exposes @Composable functions, foundation scroll states and Navigation 3 entries
            api(libs.compose.runtime)
            api(libs.compose.foundation)
            api(libs.navigation3.runtime)
            // Color (rememberNativeScroll background) is part of the public API
            api(libs.compose.ui)
        }

        iosMain.dependencies {
            // Owners provided to the headless navigation host composition
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.savedstate.compose)
            // Back handlers of a screen's content (BackHandler / NavigationBackHandler)
            implementation(libs.androidx.navigationevent.compose)
        }

        iosTest.dependencies {
            implementation(libs.compose.uiTest)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)

    val isPublishingToMavenLocal = gradle.startParameter.taskNames.any {
        it.contains("publishToMavenLocal", ignoreCase = true)
    }
    if (!isPublishingToMavenLocal) {
        signAllPublications()
    }

    coordinates(group.toString(), "navite", version.toString())

    pom {
        name = "Navite"
        description = "Native navigation for Compose Multiplatform."
        inceptionYear = "2026"
        url = "https://github.com/ienground/navite"
        licenses {
            license {
                name = "The Apache License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "ienground"
                name = "IENGROUND"
                url = "https://github.com/ienground"
            }
        }
        scm {
            url = "https://github.com/ienground/navite"
            connection = "scm:git:https://github.com/ienground/navite.git"
            developerConnection = "scm:git:https://github.com/ienground/navite.git"
        }
    }
}

// Compose UI 테스트는 부팅된 시뮬레이터의 앱 환경에서 실행합니다.
tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    standalone.set(false)
    providers.gradleProperty("iosSimulatorDevice").orNull?.let { device.set(it) }
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
