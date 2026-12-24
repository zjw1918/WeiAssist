import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.library)
}

// Agent workspaces (docs/AGENT_OS.md): the app's side of wei, which runs agents side by side in Termux.
android {
    namespace = "com.lanqi.weiassist.workspace"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

/**
 * Builds wei (wei/, Go) for Termux into generated assets, as wei/wei and wei/version. Needs Go on PATH. GOOS=android, not
 * linux: Android's app filter ends a program that uses the newer system calls Go's Linux build does.
 */
abstract class BuildWei @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val weiDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        // The version is the sources': the app replaces the one in Termux exactly when wei has changed.
        val sha = MessageDigest.getInstance("SHA-256")
        sources.files.sortedBy { it.name }.forEach { sha.update(it.name.toByteArray()); sha.update(it.readBytes()) }
        val version = sha.digest().take(6).joinToString("") { "%02x".format(it) }
        val out = File(outputDir.get().asFile.also { it.deleteRecursively() }, "wei").also { it.mkdirs() }
        exec.exec {
            workingDir = weiDir.get().asFile
            environment("CGO_ENABLED", "0"); environment("GOOS", "android"); environment("GOARCH", "arm64")
            commandLine("go", "build", "-trimpath", "-buildvcs=false", "-ldflags", "-s -w -X main.version=$version", "-o", File(out, "wei").absolutePath, ".")
        }
        File(out, "version").writeText(version)
    }
}

val weiSources = rootProject.layout.projectDirectory.dir("wei")

androidComponents {
    onVariants { variant ->
        val task = tasks.register<BuildWei>("buildWei${variant.name.replaceFirstChar(Char::uppercase)}") {
            description = "Builds wei for Termux into this variant's assets."
            weiDir.set(weiSources)
            sources.from(fileTree(weiSources) { include("*.go", "go.mod", "go.sum", "agent.sh", "guide.md"); exclude("*_test.go") })
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, BuildWei::outputDir)
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    // Android's org.json is a stub in local unit tests; use the real library there.
    testImplementation(libs.org.json)
}
