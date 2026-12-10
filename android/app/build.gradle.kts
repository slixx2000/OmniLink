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
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            // R8: the debug APK is about 38 MB, nearly all of it unshrunk library code.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures {
        compose = true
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
