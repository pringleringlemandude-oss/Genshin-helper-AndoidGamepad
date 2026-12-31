import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
}

val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

val permanentStorePath: String? = System.getenv("ANDROID_KEYSTORE_PATH")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val permanentStorePassword: String? = System.getenv("ANDROID_KEYSTORE_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val permanentKeyAlias: String? = System.getenv("ANDROID_KEY_ALIAS")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val permanentKeyPassword: String? = System.getenv("ANDROID_KEY_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }

val hasPermanentSigning = !permanentStorePath.isNullOrBlank() &&
    File(permanentStorePath).isFile &&
    !permanentStorePassword.isNullOrBlank() &&
    !permanentKeyAlias.isNullOrBlank() &&
    !permanentKeyPassword.isNullOrBlank()

android {
    namespace = "com.genshinhelper.odin"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.genshinhelper.odin"
        minSdk = 33
        targetSdk = 33
        versionCode = 26
        versionName = "1.0.1"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasPermanentSigning) {
            create("permanent") {
                storeFile = File(permanentStorePath!!)
                storePassword = permanentStorePassword
                keyAlias = permanentKeyAlias
                keyPassword = permanentKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (hasPermanentSigning) {
                signingConfig = signingConfigs.getByName("permanent")
            }
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (hasPermanentSigning) {
                signingConfigs.getByName("permanent")
            } else {
                signingConfigs.getByName("debug")
            }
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
