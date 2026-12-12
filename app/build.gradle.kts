plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.x9s.x10port"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.x9s.x10port"
        minSdk = 31
        targetSdk = 36
        versionCode = 6
        versionName = "4.1"
    }

    signingConfigs {
        create("release") {
            storeFile = file("C:/Users/Jack LY/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isDebuggable = false
            isMinifyEnabled = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("io.github.suqi8.coui.kmp:coui-ui:2.1.0")
    implementation("io.github.suqi8.coui.kmp:coui-preference:2.1.0")
    implementation("io.github.suqi8.coui.kmp:coui-icons:2.1.0")
    compileOnly(files("libs/libxposed-api-102.jar"))
}

tasks.configureEach {
    if (name.contains("check") && name.contains("AarMetadata")) {
        enabled = false
    }
}
