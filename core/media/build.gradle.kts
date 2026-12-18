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

// C++ includes the same declarations directly. Only the Kotlin side needs a generation step.
abstract class GenerateMediaProtocol : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schema: ConfigurableFileCollection

    @get:OutputDirectory abstract val output: DirectoryProperty

    private fun declarations(name: String) = schema.files.single { it.name == "$name.def" }
        .readLines().map { it.trim() }.filterNot { it.isEmpty() || it.startsWith("//") }

    private fun String.args(kind: String): List<String> {
        require(startsWith("$kind(") && endsWith(")")) { "Expected $kind: $this" }
        return substringAfter('(').dropLast(1).split(',').map { it.trim() }
    }

    private fun write(pkg: String, name: String, source: StringBuilder.() -> Unit) {
        val file = output.file("io/github/hyird/evcam/media/$pkg/$name.kt").get().asFile
        file.parentFile.mkdirs()
        file.writeText(buildString {
            appendLine("package io.github.hyird.evcam.media.$pkg")
            appendLine()
            source()
        })
    }

    @TaskAction fun generate() {
        metrics()
        val stages = declarations("recording_stage").map { it.args("STAGE") }
        require(stages.distinctBy { it[2].toInt() }.size == stages.size) { "Duplicate stage code" }
        write("recording", "RecordingStage") {
            appendLine("internal enum class RecordingStage(val code: Int, val storage: Boolean) {")
            for ((_, name, code, storage) in stages) appendLine("    $name($code, $storage),")
            appendLine("    ;")
            appendLine("    companion object {")
            appendLine("        fun fromCode(code: Int): RecordingStage = when (code) {")
            for ((_, name, code) in stages) appendLine("            $code -> $name")
            appendLine("            else -> CONFIGURATION")
            appendLine("        }")
            appendLine("    }")
            appendLine("}")
        }
        val phases = declarations("segment_phase").map { it.args("PHASE") }
        require(phases.distinctBy { it[2].toInt() }.size == phases.size) { "Duplicate segment phase code" }
        write("recording", "SegmentPhase") {
            appendLine("internal enum class SegmentPhase(val code: Int) {")
            for ((_, name, code) in phases) appendLine("    $name($code),")
            appendLine("    ;")
            appendLine("    companion object {")
            appendLine("        fun fromCode(code: Int): SegmentPhase? = entries.firstOrNull { it.code == code }")
            appendLine("    }")
            appendLine("}")
        }
        write("camera", "CaptureFormat") {
            appendLine("internal enum class CaptureFormat(val code: Int) {")
            for (line in declarations("capture_format")) {
                val (name, code) = line.args("FORMAT")
                appendLine("    $name($code),")
            }
            appendLine("}")
        }
        val modes = declarations("encoder_mode").map { it.args("MODE") }
        require(modes.map { it.drop(2) }.toSet().size == 8 && modes.size == 8) { "Incomplete encoder modes" }
        write("jni", "RecordingStart") {
            appendLine("import io.github.hyird.evcam.media.recording.EncodingProfile")
            appendLine("internal enum class EncoderMode(val code: Int, val hevc: Boolean, val dual: Boolean, val cbr: Boolean) {")
            for ((name, code, hevc, dual, cbr) in modes) appendLine("    $name($code, $hevc, $dual, $cbr),")
            appendLine("    ;")
            appendLine("    companion object {")
            appendLine("        fun of(profile: EncodingProfile) = entries.first {")
            appendLine("            it.hevc == profile.hevc && it.dual == profile.dual && it.cbr == profile.cbr")
            appendLine("        }")
            appendLine("    }")
            appendLine("}")
            val start = declarations("recording_start")
            appendLine("internal object RecordingStart {")
            appendLine("    const val VERSION = ${start.first().args("VERSION").single().toInt()}")
            appendLine("    fun pack(profile: EncodingProfile, durationMs: Long, wallMs: Long, reserveBytes: Long) = longArrayOf(")
            for (field in start.drop(1)) appendLine("        ${field.args("FIELD")[1]},")
            appendLine("    )")
            appendLine("}")
        }
        write("jni", "LensLayout") {
            val lens = declarations("lens")
            appendLine("import io.github.hyird.evcam.domain.settings.FisheyeParams")
            appendLine("internal object LensLayout {")
            appendLine("    const val VERSION = ${lens.first().args("VERSION").single().toInt()}")
            appendLine("    const val STRIDE = ${lens.size - 1}")
            appendLine("    fun put(values: FloatArray, slot: Int, profile: FisheyeParams) {")
            appendLine("        val offset = slot * STRIDE")
            lens.drop(1).forEachIndexed { i, field ->
                appendLine("        values[offset + $i] = profile.${field.args("FIELD").single()}")
            }
            appendLine("    }")
            appendLine("}")
        }
    }

    private fun metrics() {
        val fields = declarations("metrics")
        val version = fields.first().args("VERSION").single().toInt()
        var header = 0
        var stride = 0
        write("jni", "MetricLayout") {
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
    }
}

androidComponents.onVariants { variant ->
    val generate = tasks.register<GenerateMediaProtocol>("generate${variant.name.replaceFirstChar { it.uppercase() }}MetricLayout") {
        schema.from(layout.projectDirectory.dir("src/main/cpp/jni").asFileTree.matching { include("*.def") })
    }
    checkNotNull(variant.sources.kotlin).addGeneratedSourceDirectory(generate, GenerateMediaProtocol::output)
}

dependencies {
    api(project(":core:media-api"))
    implementation(project(":core:settings"))
    implementation(project(":core:storage"))
    implementation(project(":core:platform"))
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.test.runner)
}
