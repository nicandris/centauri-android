import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from an untracked keystore.properties (storeFile, storePassword, keyAlias,
// keyPassword). Without it the release APK is left unsigned, which is what F-Droid builds expect.
val keystoreProps = rootProject.file("keystore.properties").takeIf { it.exists() }
    ?.let { f -> Properties().apply { f.inputStream().use(::load) } }

android {
    namespace = "app.centauri.remote"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "app.centauri.remote"
        minSdk = 33
        targetSdk = 37
        versionCode = 40
        versionName = "1.1.6"
        // -PnoUpdateCheck: no "newer release on GitHub" check or banner, for stores that update the app themselves (F-Droid).
        buildConfigField("boolean", "UPDATE_CHECK", (!project.hasProperty("noUpdateCheck")).toString())
    }

    signingConfigs {
        if (keystoreProps != null) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        // ./gradlew createDebugUnitTestCoverageReport → app/build/reports/coverage/test/debug/
        debug {
            enableUnitTestCoverage = true
            // -Pshots: installs beside the real app, so demo-mode screenshots don't forget its printer.
            if (project.hasProperty("shots")) applicationIdSuffix = ".shots"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true // UPDATE_CHECK
    }
    // Lists the translations for Android 13+'s per-app language setting.
    androidResources { generateLocaleConfig = true }
    // No Google-encrypted dependency metadata in the APK: F-Droid's scanner rejects it and it
    // breaks reproducible builds.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true // Robolectric reads R.string
        // Robolectric's native runtime reaches into FileDescriptor, closed by default on newer JDKs.
        unitTests.all {
            // Count code run inside Robolectric's sandbox classloader too.
            it.extensions.configure<JacocoTaskExtension> {
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
            // It also loads its native graphics library, which newer JDKs only allow when asked.
            it.jvmArgs(
                "--add-opens=java.base/java.io=ALL-UNNAMED", "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
                "--enable-native-access=ALL-UNNAMED",
            )
        }
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
}

// The release notes (the changelogs GitHub and F-Droid show) as one asset for About → What's new: each
// release's versionName on a line, then its notes, newest first, a blank line between releases.
abstract class ReleaseNotes : DefaultTask() {
    @get:InputDirectory abstract val notes: DirectoryProperty
    @get:InputFile abstract val versions: RegularFileProperty
    @get:Input abstract val current: MapProperty<String, String>
    @get:OutputDirectory abstract val out: DirectoryProperty

    @TaskAction
    fun write() {
        val names = Properties().apply { versions.get().asFile.inputStream().use(::load) }
        current.get().forEach { (code, name) -> names[code] = name }
        val text = notes.get().asFile.listFiles { f -> f.name.matches(Regex("""\d+\.txt""")) }.orEmpty()
            .sortedByDescending { it.nameWithoutExtension.toInt() }
            .joinToString("\n") { f ->
                val name = names.getProperty(f.nameWithoutExtension)
                    ?: throw GradleException("No versionName for ${f.name}: add ${f.nameWithoutExtension}=<name> to ${versions.get().asFile}")
                "$name\n" + f.readLines().filter { it.isNotBlank() }.joinToString("\n") + "\n"
            }
        out.get().file("release-notes.txt").asFile.writeText(text)
    }
}

val releaseNotes = tasks.register<ReleaseNotes>("releaseNotes") {
    notes.set(rootProject.layout.projectDirectory.dir("fastlane/metadata/android/en-US/changelogs"))
    versions.set(layout.projectDirectory.file("versions.properties"))
    current.put(android.defaultConfig.versionCode.toString(), android.defaultConfig.versionName.orEmpty())
    out.set(layout.buildDirectory.dir("generated/releaseNotes"))
}
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(releaseNotes, ReleaseNotes::out) }

// ./gradlew verifyDebugUnitTestCoverage: fails when unit tests stop covering the non-UI code
// (Compose screens are left to manual testing, see TODO.md).
tasks.register<JacocoCoverageVerification>("verifyDebugUnitTestCoverage") {
    dependsOn("testDebugUnitTest")
    executionData(layout.buildDirectory.file("outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec"))
    sourceDirectories.from("src/main/java")
    classDirectories.from(
        fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
            exclude(
                "**/R.class", "**/R$*", "**/BuildConfig*", "**/ComposableSingletons*",
                // Composables and their UI-only state holders.
                "**/AboutKt*", "**/LabsKt*", "**/LibraryKt*", "**/MainActivity*", "**/SettingsKt*",
                "**/StatusScreenKt*", "**/SpoolTagSheetKt*", "**/SpoolServerSheetKt*", "**/StickerLink*", "**/ThemeKt*", "**/Screen.class", "**/Tab.class", "**/Change.class",
                "**/Change$*.class", "**/StartPrint.class", "**/Confirm.class", "**/SettingsDialog.class",
                "**/SettingsDialog$*.class", "**/OpenRequest.class", "**/TagWrite.class",
            )
        },
    )
    violationRules { rule { limit { counter = "LINE"; minimum = "1.00".toBigDecimal() } } }
    // With no classes or no data JaCoCo's ratio is 0/0 and the rule passes, so an AGP that moves
    // either path would turn the gate off silently.
    val classes = classDirectories
    val exec = executionData
    doFirst {
        check(classes.asFileTree.any { it.extension == "class" }) { "Coverage: no classes to measure; did AGP move its output?" }
        check(exec.files.all { it.exists() }) { "Coverage: no execution data; did AGP move it?" }
    }
}
