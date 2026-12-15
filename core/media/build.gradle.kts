plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.hyird.evcam.media"
    compileSdk {
        version = release(libs.versions.androidCompileSdk.get().toInt()) {
            minorApiLevel = libs.versions.androidCompileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.androidBuildTools.get()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.androidMinSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
        consumerProguardFiles("consumer-rules.pro")
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Compile both sides of the packed JNI snapshot from the same field order.
abstract class GenerateMetricLayout : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schema: RegularFileProperty

    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun generate() {
        val fields = schema.get().asFile.readLines().map { it.trim() }
            .filterNot { it.isEmpty() || it.startsWith("//") }
        val version = fields.first().removePrefix("VERSION(").removeSuffix(")").toInt()
        var header = 0
        var stride = 0
        val source = buildString {
            appendLine("package io.github.hyird.evcam.media.jni")
            appendLine("internal object MetricLayout {")
            appendLine("    const val VERSION = $version")
            for (field in fields.drop(1)) {
                val name = field.substringAfter('(').substringBefore(',').trim()
                val index = when (field.substringBefore('(')) {
                    "FIELD" -> header++
                    "CAMERA" -> stride++
                    else -> error("Unknown metrics declaration: $field")
                }
                appendLine("    const val $name = $index")
            }
            appendLine("    const val HEADER_SIZE = $header")
            appendLine("    const val STRIDE = $stride")
            appendLine("}")
        }
        val file = output.file("io/github/hyird/evcam/media/jni/MetricLayout.kt").get().asFile
        file.parentFile.mkdirs()
        file.writeText(source)
    }
}

androidComponents.onVariants { variant ->
    val generate = tasks.register<GenerateMetricLayout>("generate${variant.name.replaceFirstChar { it.uppercase() }}MetricLayout") {
        schema.set(layout.projectDirectory.file("src/main/cpp/jni/metrics.def"))
    }
    checkNotNull(variant.sources.kotlin).addGeneratedSourceDirectory(generate, GenerateMetricLayout::output)
}

dependencies {
    api(project(":core:domain"))
    implementation(project(":core:platform"))
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.test.runner)
}
