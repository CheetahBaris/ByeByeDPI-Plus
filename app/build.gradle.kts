import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val abis = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

// --- Release signing (the fork's own keystore). Credentials are read from the
// environment or local.properties (gitignored); the keystore file itself is
// never committed. Mirrors the pattern used in the ByeByeDPI-x-tg project.
// If not configured, the release APK builds UNSIGNED (debug/smoke still work). ---
val localProperties = Properties().apply {
    val f = rootDir.resolve("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingSecret(name: String): String? =
    System.getenv(name) ?: localProperties.getProperty(name)
val releaseKeystoreFile = file(signingSecret("KEYSTORE_FILE") ?: "release.keystore")
val releaseKeystorePassword = signingSecret("KEYSTORE_PASSWORD")
val releaseKeyAlias = signingSecret("KEY_ALIAS")
val releaseKeyPassword = signingSecret("KEY_PASSWORD")
val releaseSigningReady = releaseKeystoreFile.exists() &&
        releaseKeystorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null
if (!releaseSigningReady) {
    println("WARNING: release signing is not configured " +
        "(set KEYSTORE_FILE/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD in local.properties); " +
        "the release APK will be UNSIGNED.")
}

android {
    namespace = "io.github.romanvht.byedpi"
    //noinspection GradleDependency
    compileSdk = 36
    // Local deviation: upstream pins 27.2.12479018, whose SDK install here was
    // broken (partial .installer only). 27.3.13750724 (r27d) is installed and
    // ABI-compatible for the C engine. Revisit if upstream NDK is installed.
    ndkVersion = "27.3.13750724"

    defaultConfig {
        // Rebrand: the fork's own applicationId so it can be installed alongside
        // the original (FershAni) app on the same device. The namespace stays
        // io.github.romanvht.byedpi because JNI native methods bind to that
        // package (see byedpi-jni.c), not to the applicationId.
        applicationId = "io.github.cheetahbaris.byedpiplus"
        minSdk = 21
        //noinspection OldTargetApi
        targetSdk = 34
        versionCode = 100
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.addAll(abis)
        }
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    buildTypes {
        release {
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}\"")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}-debug\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }

    sourceSets {
        getByName("main") {
            // Separate dir for prebuilt libtgwsproxy.so so runNdkBuild never wipes it
            jniLibs.srcDirs("src/main/jniLibs", "src/main/tglibs")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // https://android.izzysoft.de/articles/named/iod-scan-apkchecks?lang=en#blobs
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = true
        }
    }
}

dependencies {
    //noinspection GradleDependency
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}

tasks.register<Exec>("runNdkBuild") {
    group = "build"

    val ndkDir = android.ndkDirectory
    executable = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        "$ndkDir\\ndk-build.cmd"
    } else {
        "$ndkDir/ndk-build"
    }
    setArgs(listOf(
        "-j${Runtime.getRuntime().availableProcessors()}",
        "NDK_PROJECT_PATH=build/intermediates/ndkBuild",
        "NDK_LIBS_OUT=src/main/jniLibs",
        "APP_BUILD_SCRIPT=src/main/jni/Android.mk",
        "NDK_APPLICATION_MK=src/main/jni/Application.mk"
    ))

    println("Command: $commandLine")
}

tasks.preBuild {
    dependsOn("runNdkBuild")
}