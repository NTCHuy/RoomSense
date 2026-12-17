plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// Opt-in native Oboe C++/NDK full-duplex backend (requires Android NDK + CMake 3.22+).
// Default `false` uses the pure-Kotlin AudioTrack/AudioRecord low-latency FastMixer backend so
// the project builds cleanly without requiring NDK installation.
// Enable via: ./gradlew :app:assembleDebug -Proomsense.enableOboe=true
val enableOboe = providers.gradleProperty("roomsense.enableOboe")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
    .get()

android {
    namespace = "com.roomsense.sensor.acoustic"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        if (enableOboe) {
            externalNativeBuild {
                cmake {
                    arguments("-DANDROID_STL=c++_shared")
                    cppFlags("-std=c++17", "-O3")
                }
            }
        }
    }

    if (enableOboe) {
        buildFeatures {
            prefab = true
        }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.spatial)
    implementation(projects.core.sensors)

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    if (enableOboe) {
        implementation(libs.oboe)
    }

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit4)
}
