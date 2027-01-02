import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

plugins {
    `java-library`
    kotlin("jvm") version "2.2.10"
}

group = "org.usanami"
version = "1.7.1"

val tsukiVersion = "1.3.0"

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=kotlin.contracts.ExperimentalContracts",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=tsuki.InternalParsersApi",
        )
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Everything here is provided by the Usanami app at runtime; the plugin jar
// must not bundle any of it.
val dexTool by configurations.creating
val dexLibs by configurations.creating

dependencies {
    compileOnly("com.github.UsagiApp:Unm-Tsuki:$tsukiVersion")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    compileOnly("org.jsoup:jsoup:1.17.2")
    compileOnly("com.squareup.okhttp3:okhttp:5.3.2")
    compileOnly("org.json:json:20251224")

    testImplementation("com.github.UsagiApp:Unm-Tsuki:$tsukiVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("org.jsoup:jsoup:1.17.2")
    testImplementation("com.squareup.okhttp3:okhttp:5.3.2")
    testImplementation("org.json:json:20251224")
    testImplementation("androidx.collection:collection-jvm:1.6.0")

    // Classpath used only for D8 desugaring; not packaged into the plugin.
    dexTool("com.android.tools:r8:8.13.25")
    dexLibs("com.github.UsagiApp:Unm-Tsuki:$tsukiVersion")
    dexLibs("org.jetbrains.kotlin:kotlin-stdlib:2.2.10")
    dexLibs("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    dexLibs("org.jsoup:jsoup:1.17.2")
    dexLibs("com.squareup.okhttp3:okhttp:5.3.2")
    dexLibs("org.json:json:20251224")
    dexLibs("androidx.collection:collection-jvm:1.6.0")
}

tasks.jar {
    archiveFileName.set("sang765.jar")
}

tasks.register<JavaExec>("liveTest") {
    group = "verification"
    description = "Runs HentaiZ parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.vi.HentaiZLiveTestKt")
}

tasks.register<JavaExec>("animeVietSubLiveTest") {
    group = "verification"
    description = "Runs AnimeVietSub parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.vi.AnimeVietSubLiveTestKt")
}

tasks.register<JavaExec>("hhpandaLiveTest") {
    group = "verification"
    description = "Runs HHPanda parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.vi.HHPandaLiveTestKt")
}

tasks.register<JavaExec>("animeOnsenLiveTest") {
    group = "verification"
    description = "Runs AnimeOnsen parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.en.AnimeOnsenLiveTestKt")
}

tasks.register<JavaExec>("xvideosLiveTest") {
    group = "verification"
    description = "Runs XVideos parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.en.XVideosLiveTestKt")
}

tasks.register<JavaExec>("rule34VideosLiveTest") {
    group = "verification"
    description = "Runs Rule34Videos parser against the live website"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("tsuki.site.en.Rule34VideosLiveTestKt")
}

/**
 * Converts the plugin classes to DEX and packs them into dist/sang765.jar.
 * Usanami loads plugins through DexClassLoader, so the jar has to contain a
 * classes.dex file at its root.
 */
abstract class DexJarTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    @get:InputFiles
    abstract val toolClasspath: ConfigurableFileCollection

    @get:InputFiles
    abstract val libraryClasspath: ConfigurableFileCollection

    @get:InputFile
    abstract val classesJar: RegularFileProperty

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @get:Optional
    @get:InputFile
    abstract val androidJar: RegularFileProperty

    @TaskAction
    fun run() {
        val outDir = temporaryDir.resolve("dex").apply {
            deleteRecursively()
            mkdirs()
        }
        val args = mutableListOf("--release", "--min-api", "21")
        if (androidJar.isPresent) {
            args += listOf("--lib", androidJar.get().asFile.absolutePath)
        }
        libraryClasspath.files.sortedBy { it.name }.forEach {
            args += listOf("--classpath", it.absolutePath)
        }
        args += listOf("--output", outDir.absolutePath, classesJar.get().asFile.absolutePath)

        execOperations.javaexec {
            classpath = toolClasspath
            mainClass.set("com.android.tools.r8.D8")
            args(args)
        }

        val dex = outDir.resolve("classes.dex")
        check(dex.isFile) { "D8 did not produce classes.dex" }
        val dist = outputJar.get().asFile
        dist.parentFile.mkdirs()
        ZipOutputStream(dist.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            dex.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
        logger.lifecycle("Built: ${dist.absolutePath}")
    }
}

tasks.register<DexJarTask>("dexJar") {
    group = "build"
    description = "Builds dist/sang765.jar containing classes.dex"
    dependsOn(tasks.jar)
    toolClasspath.from(dexTool)
    libraryClasspath.from(dexLibs)
    classesJar.set(tasks.jar.flatMap { it.archiveFile })
    outputJar.set(layout.projectDirectory.file("dist/sang765.jar"))
    findAndroidJar()?.let { androidJar.set(it) }
}

fun findAndroidJar(): File? {
    val roots = listOfNotNull(
        System.getenv("ANDROID_JAR")?.let(::File),
        System.getenv("ANDROID_HOME")?.let { File(it, "platforms") },
        System.getenv("ANDROID_SDK_ROOT")?.let { File(it, "platforms") },
        File(System.getProperty("user.home"), "Android/Sdk/platforms"),
    )
    for (root in roots) {
        if (root.isFile && root.name.endsWith(".jar")) return root
        val platforms = root.listFiles { f -> f.isDirectory && f.name.startsWith("android-") } ?: continue
        val jar = platforms
            .sortedBy { d -> d.name.substringAfter("android-").substringBefore('.').toIntOrNull() ?: 0 }
            .lastOrNull { File(it, "android.jar").isFile }
            ?.let { File(it, "android.jar") }
        if (jar != null) return jar
    }
    return null
}
