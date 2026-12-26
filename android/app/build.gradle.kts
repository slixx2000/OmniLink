plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.protobuf)
}

android {
    namespace = "dev.omnilink"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "dev.omnilink"
        // Android 10: proposed in the project plan, not yet a compatibility promise.
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }

    // The release key comes from the environment (the release workflow's secrets); without it a release build
    // is unsigned. Its backup is the maintainer's: losing it means no update installs over existing installs.
    val keystore = System.getenv("OMNILINK_KEYSTORE")
    if (keystore != null) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("OMNILINK_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("OMNILINK_KEY_ALIAS")
            keyPassword = System.getenv("OMNILINK_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            // R8: the debug APK is about 38 MB, nearly all of it unshrunk library code.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures {
        compose = true
    }

    lint {
        // Only calls newer than minSdk: the one finding that crashes on a phone we do not have here.
        checkOnly += "NewApi"
    }

    sourceSets.named("main") {
        // The shared schemas are the source of truth; nothing generated is committed.
        // The protobuf plugin adds `proto` as an extension with no Kotlin DSL accessor.
        (this as ExtensionAware).extensions.getByName<SourceDirectorySet>("proto")
            .srcDir("../../protocol/schemas")
    }
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") { option("lite") }
                create("kotlin") { option("lite") }
            }
        }
    }
}

dependencies {
    implementation(libs.protobuf.kotlin.lite)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    // QR scanning without Google Play Services.
    implementation(libs.zxing.embedded)

    testImplementation(libs.junit)
}
