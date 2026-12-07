plugins {
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.workspace"
    ndkVersion = "28.2.13676358"
    testOptions.unitTests.all {
        it.systemProperty("miffan.p7a.testProperties", providers.gradleProperty("p7aTestProperties")
            .getOrElse(rootProject.file(".deps/windows-spike/p7-test.properties").absolutePath))
    }

    // PRoot is launched by filesystem path rather than System.loadLibrary(). This also makes
    // the standalone instrumentation APK mirror the main app's extracted-JNI packaging.
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += ""
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.xz)
    api(libs.jsch)
    api(project(":cuaspace"))
    implementation(libs.bouncycastle)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.apache.sshd.core)
    testImplementation(libs.apache.sshd.sftp)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
