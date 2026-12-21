import com.android.build.api.variant.LibraryAndroidComponentsExtension
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RelativePath
import javax.inject.Inject

// torrent-engine: a BitTorrent streaming engine for Android apps (README.md).
// Kotlin API on top of a Go core (anacrolix/torrent, bound with gomobile).
//
// The Go half is built by go/build.sh into go/build/torrentengine.aar; the task
// unpackGoAar below takes its classes.jar and libgojni.so files and puts them
// into this module's own .aar. With -PtorrentEngine.goAar=<path> a prebuilt
// gomobile .aar is used instead and Go is not needed at all.

plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

val engineGroup = "io.github.shikaban33"
val engineArtifact = "torrent-engine"
val engineVersion: String = providers.gradleProperty("torrentEngine.version").getOrElse("0.1.0-SNAPSHOT")

group = engineGroup
version = engineVersion

android {
    namespace = "io.github.shikaban33.torrentengine"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 26 // gomobile builds the Go code for API 26 (go/build.sh -androidapi 26)
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false // the app that uses the library shrinks it (consumer-rules.pro)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

// ── The Go half ──────────────────────────────────────────────────────────────

/** Unpacks gomobile's .aar: classes.jar to [classesDir], the jni/<abi> libraries to [jniDir]. */
abstract class UnpackGoAar : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val aar: RegularFileProperty

    @get:OutputDirectory
    abstract val jniDir: DirectoryProperty

    @get:OutputDirectory
    abstract val classesDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @get:Inject
    abstract val archives: ArchiveOperations

    @TaskAction
    fun unpack() {
        val zip = archives.zipTree(aar.get().asFile)
        fs.sync {
            from(zip) {
                include("jni/**")
                eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
            }
            includeEmptyDirs = false
            into(jniDir)
        }
        fs.sync {
            from(zip) { include("classes.jar") }
            rename { "gobind.jar" }
            into(classesDir)
        }
    }
}

val goDir = layout.projectDirectory.dir("go")
val prebuiltGoAar = providers.gradleProperty("torrentEngine.goAar")

/** The shell that runs go/build.sh: Git Bash on Windows (not WSL's bash.exe), bash elsewhere. */
val bash: String by lazy {
    providers.gradleProperty("torrentEngine.bash").orNull?.let { return@lazy it }
    if (!System.getProperty("os.name").startsWith("Windows")) return@lazy "bash"
    // Git for Windows: next to git.exe on PATH (<git>/cmd/git.exe → <git>/bin/bash.exe), or the usual place.
    // Never plain "bash": on Windows that can be WSL's System32\bash.exe
    val fromPath = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
        .map { File(it, "git.exe") }.firstOrNull { it.isFile }
        ?.let { git ->
            // <git>/cmd/git.exe or <git>/mingw64/bin/git.exe: try both one and two levels up
            listOfNotNull(git.parentFile?.parentFile, git.parentFile?.parentFile?.parentFile)
                .flatMap { root -> listOf(File(root, "bin/bash.exe"), File(root, "usr/bin/bash.exe")) }
        }
        .orEmpty()
    (fromPath + File("C:/Program Files/Git/bin/bash.exe")).firstOrNull { it.isFile }?.path
        ?: error("Git Bash not found: pass -PtorrentEngine.bash=<path to bash.exe>, or -PtorrentEngine.goAar=<prebuilt .aar>")
}

val buildGoAar = tasks.register<Exec>("buildGoAar") {
    description = "Builds go/build/torrentengine.aar with gomobile (needs Go, gomobile, gobind and the NDK)"
    group = "build"
    workingDir = goDir.asFile
    commandLine(bash, "build.sh")
    // Gradle builds only build: the workflow (and a person) run the Go tests through build.sh itself
    environment("SKIP_GO_TESTS", providers.gradleProperty("torrentEngine.goTests").map { if (it == "true") "0" else "1" }.getOrElse("1"))
    // gomobile runs javac: give it the JDK Gradle runs on
    environment("JAVA_HOME", System.getProperty("java.home"))
    inputs.files(fileTree(goDir) { include("**/*.go", "go.mod", "go.sum", "build.sh", "env.sh") })
        .withPropertyName("goSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("tags", "nowebtorrent nosqlite")
    outputs.file(goDir.file("build/torrentengine.aar"))
}

val unpackGoAar = tasks.register<UnpackGoAar>("unpackGoAar") {
    description = "Takes classes.jar and the native libraries out of the gomobile .aar"
    if (prebuiltGoAar.isPresent) {
        aar.set(file(prebuiltGoAar.get())) // absolute, or relative to torrent-engine/
    } else {
        aar.set(goDir.file("build/torrentengine.aar"))
        dependsOn(buildGoAar)
    }
    classesDir.set(layout.buildDirectory.dir("go/classes"))
    // jniDir: set by addGeneratedSourceDirectory below
}

extensions.getByType<LibraryAndroidComponentsExtension>().onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(unpackGoAar, UnpackGoAar::jniDir)
}

dependencies {
    // The gomobile Java classes (go.Seq and io.github.shikaban33.torrentengine.gobind.*):
    // a local jar, so it is packed into this library's .aar (libs/)
    implementation(files(unpackGoAar.flatMap { it.classesDir.file("gobind.jar") }))
    api(libs.kotlinx.coroutines.android)

    // JVM unit tests of the pure helpers (Logic.kt): :torrent-engine:testDebugUnitTest
    testImplementation(libs.junit)
}

// ── Publishing: GitHub Packages ──────────────────────────────────────────────
// ./gradlew :torrent-engine:publishReleasePublicationToGitHubPackagesRepository -PtorrentEngine.version=0.2.0
// Credentials: GITHUB_ACTOR / GITHUB_TOKEN, or gpr.user / gpr.key in ~/.gradle/gradle.properties. Never in the repo.

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = engineGroup
            artifactId = engineArtifact
            version = engineVersion
            afterEvaluate {
                from(components["release"])
            }
            pom {
                name.set("torrent-engine")
                description.set("BitTorrent streaming engine for Android (anacrolix/torrent via gomobile) with a seekable reader and a loopback HTTP server")
                url.set("https://github.com/Shikaban33/project-packages/tree/main/torrent-engine")
                licenses {
                    license {
                        name.set("MPL-2.0 (anacrolix/torrent and others), see README.md")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Shikaban33/project-packages")
            credentials {
                username = providers.environmentVariable("GITHUB_ACTOR").orElse(providers.gradleProperty("gpr.user")).orNull
                password = providers.environmentVariable("GITHUB_TOKEN").orElse(providers.gradleProperty("gpr.key")).orNull
            }
        }
    }
}
