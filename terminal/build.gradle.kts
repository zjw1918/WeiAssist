plugins {
    alias(libs.plugins.android.library)
}

// A terminal: Termux's terminal-emulator and terminal-view (Apache License 2.0, version 0.118.3), kept as they are except
// for TerminalSession, whose bytes come from a connection here instead of a process. See README.md.
android {
    namespace = "com.termux.view"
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
    lint {
        // Not our code: changes would make it harder to take a newer version.
        checkReleaseBuilds = false
        abortOnError = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    testImplementation(libs.junit)
}
