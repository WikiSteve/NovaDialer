import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.FilterConfiguration
import java.io.FileInputStream
import java.util.Properties

val enableAbiSplits = providers.gradleProperty("abiSplits")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val labAbi = providers.gradleProperty("simLabAbi").orNull
require(labAbi == null || (!enableAbiSplits && labAbi in setOf("arm64-v8a", "x86_64"))) {
    "Choose arm64-v8a or x86_64 for simLabAbi and disable abiSplits"
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        load(FileInputStream(keystorePropertiesFile))
    }
}

android {
    namespace = "org.novadialer.phone"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.novadialer.phone"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.1.8"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (!enableAbiSplits) {
            ndk {
                abiFilters += labAbi?.let { listOf(it) } ?: listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    if (enableAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = true
            }
        }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        create("simLab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".simlab"
            versionNameSuffix = "-alpha"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "SMS_ROLE_EXPERIMENT", "true")
            buildConfigField("boolean", "MMS_LAB_ENABLED", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        // Strip unused ~8.5 MB of Linphone sample tracks & MKV ringtones while keeping rootca.pem, grammars, and tones
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:dont_wait_too_long.mkv:its_a_game.mkv:soft_as_snow.mkv:house_keeping.mkv:four_hands_together.mkv:notes_of_the_optimistic.mkv:leaving_dreams.mkv:toy-mono.wav:hello16000.wav:hello8000.wav"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += "lib/x86/**"
            if (labAbi != "x86_64") excludes += "lib/x86_64/**"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// Single-ABI builds are exclusive to the isolated alpha package.
androidComponents.beforeVariants { variant ->
    if (labAbi != null && variant.buildType != "simLab") variant.enable = false
}

if (enableAbiSplits) {
    val abiCodes = mapOf(
        "armeabi-v7a" to 1,
        "arm64-v8a" to 2
    )
    androidComponents {
        onVariants { variant ->
            val baseCode = android.defaultConfig.versionCode ?: 11
            variant.outputs.forEach { output ->
                val abiFilter = output.filters
                    .find { it.filterType == FilterConfiguration.FilterType.ABI }
                    ?.identifier
                val abiOffset = if (abiFilter != null) abiCodes[abiFilter] ?: 0 else 0
                output.versionCode.set(baseCode * 10 + abiOffset)
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.linphone.sdk) {
        exclude(group = "com.google.firebase")
        exclude(group = "com.google.android.gms")
    }
    implementation(files("libs/tailscale-bridge.aar"))

    testImplementation(libs.junit)
    debugImplementation(libs.androidx.ui.tooling)
}

// ---------------------------------------------------------------------------
// 16 KiB early gate (see ALIGN16K.md).
//
// For every variant, a verification task is registered through the AGP
// variant API and wired into that variant's preBuild lifecycle task, so it
// runs *before* compilation. It grades every prebuilt native library AGP has
// already resolved for the variant (runtimeConfiguration: local file deps
// such as libs/tailscale-bridge.aar plus all transitive AARs, opened as
// zips) together with the variant's jniLibs source directories, for each
// shipped 64-bit ABI (ABI-filtered variant outputs when splits/filters are
// declared; otherwise every 64-bit ABI present -- strictly fail-closed).
//
// Boundary: libraries *generated during* the build (externalNativeBuild
// outputs, custom transforms that synthesise .so files) do not exist before
// compilation and cannot be inspected here; this repo has none. Those stay
// covered by the final APK gate (scripts/verify-16k-apk.py) wired as a
// required job in .github/workflows/android-ci.yml.
// ---------------------------------------------------------------------------
androidComponents.onVariants { variant ->
    val appVariant = variant as? ApplicationVariant ?: return@onVariants
    val variantLabel = variant.name.replaceFirstChar { it.uppercase() }
    val verifyTask = tasks.register<Exec>("verify${variantLabel}16kNativeInputs") {
        description = "Fail before compilation if any resolved prebuilt native " +
            "library for a shipped 64-bit ABI is not 16 KiB aligned."
        group = "verification"
        val checkerScript = rootProject.file("scripts/check-16k-native-inputs.py")
        val verifierScript = rootProject.file("scripts/verify-16k-apk.py")
        // Inputs are snapshot-hashed, so a changed dependency, script, or
        // jniLibs source re-runs the gate; an unchanged passing set may be
        // reported UP-TO-DATE (the bytes are provably the same).
        inputs.files(variant.runtimeConfiguration)
        inputs.files(checkerScript, verifierScript)
        inputs.files(variant.sources.jniLibs!!.all)
        doFirst {
            val shipped64Abis = appVariant.outputs.flatMap { output ->
                output.filters
                    .filter { it.filterType == FilterConfiguration.FilterType.ABI }
                    .map { it.identifier }
            }.distinct().filter { it == "arm64-v8a" || it == "x86_64" }
            val jniLibDirs = variant.sources.jniLibs!!.all.get().flatten().map { it.asFile }.filter { it.exists() }
            val command = mutableListOf("python3", checkerScript.absolutePath)
            // Universal APKs have no output filter. Use the default ARM ABI set.
            command += listOf("--require-nova-libs", "--abi",
                shipped64Abis.ifEmpty { listOf(labAbi ?: "arm64-v8a") }.joinToString(","))
            command += variant.runtimeConfiguration.files.map { it.absolutePath }
            command += jniLibDirs.map { it.absolutePath }
            commandLine(command)
        }
    }
    variant.lifecycleTasks.registerPreBuild(verifyTask)
}
