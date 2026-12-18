plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.hyird.evcam"
    compileSdk {
        version = release(libs.versions.androidCompileSdk.get().toInt()) {
            minorApiLevel = libs.versions.androidCompileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.androidBuildTools.get()
    ndkVersion = libs.versions.ndk.get()

    // 签名配置 (使用 AOSP 公共测试签名)
    signingConfigs {
        create("release") {
            storeFile = file("../keystore/release.jks")
            storePassword = "android"
            keyAlias = "apkeasytool"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "io.github.hyird.evcam"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = 36
        versionCode = 13
        versionName = "1.0.12"

        // Build the proposed release without changing the last published version on disk.
        providers.gradleProperty("evcam.publishVersion").orNull?.let { version ->
            val (name, code) = version.split('+')
            versionName = name
            versionCode = code.toInt()
        }

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            // 使用签名配置
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        viewBinding = true
        aidl = true
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:platform"))
    implementation(project(":core:settings"))
    implementation(project(":core:storage"))
    implementation(project(":core:runtime"))
    implementation(project(":core:update"))
    implementation(project(":core:vehicle"))
    implementation(project(":core:media"))

    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.constraintlayout)
    implementation(libs.recyclerview)
    implementation(libs.swiperefreshlayout)
    implementation(libs.work.runtime)
    implementation(libs.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.coroutines.test)
}
