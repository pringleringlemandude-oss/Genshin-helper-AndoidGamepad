plugins {
    id("com.android.application")
}

android {
    namespace = "com.genshinhelper.odin"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.genshinhelper.odin"
        minSdk = 33
        targetSdk = 33
        versionCode = 10
        versionName = "0.5.3-odin2"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
