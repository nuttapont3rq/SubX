plugins {
    id("com.android.application")
}

android {
    namespace = "com.subx.subtitletool"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.subx.subtitletool"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        ndk {
            // SenseVoice + ONNX Runtime 只需要 arm64（模拟器/旧机可自行加 abiFilters）
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1,LGPL3.0,NOTICE.txt,DEPENDENCIES}"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }

    aaptOptions {
        noCompress("onnx", "txt", "json")
    }

}

dependencies {
    // sherpa-onnx 2.0.3 AAR 里的 Java 类由 Kotlin 编译，运行时必须有 kotlin-stdlib
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
    implementation(fileTree(mapOf("dir" to "$rootDir/libs", "include" to listOf("*.aar", "*.jar"))))
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("androidx.core:core:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
}
