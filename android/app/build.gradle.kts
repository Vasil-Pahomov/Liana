import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The version of a published build comes from its tag: -PappVersion=1.2.3 (.github/workflows/mapper-release.yml).
// Android takes an APK for an update by versionCode alone, so it is made of the same three numbers.
val appVersion: String? = providers.gradleProperty("appVersion").orNull
val appVersionCode: Int? = appVersion?.let { version ->
    val parts = Regex("""(\d{1,4})\.(\d{1,2})\.(\d{1,2})""").matchEntire(version)
        ?: throw GradleException("appVersion is '$version': it must be MAJOR.MINOR.PATCH with MINOR and PATCH below 100")
    val (major, minor, patch) = parts.destructured
    major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
}

// The key of the published builds is not in the repository. Its file and password come from the environment;
// without them the release build stays unsigned, as it is on a developer's computer.
val releaseKeystore: String? = providers.environmentVariable("LIANA_MAPPER_KEYSTORE").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "io.github.vasilpahomov.lianamapper.app"

    // android-35 and build-tools 35.0.1 are what is installed; newer AndroidX releases need 36
    compileSdk = 35
    buildToolsVersion = "35.0.1"

    defaultConfig {
        applicationId = "io.github.vasilpahomov.lianamapper"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode ?: 1
        versionName = appVersion ?: "0.1.0"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                val password = providers.environmentVariable("LIANA_MAPPER_KEYSTORE_PASSWORD").orNull
                    ?: throw GradleException("LIANA_MAPPER_KEYSTORE is set, LIANA_MAPPER_KEYSTORE_PASSWORD is not")
                storeFile = file(releaseKeystore)
                storePassword = password
                keyAlias = providers.environmentVariable("LIANA_MAPPER_KEY_ALIAS").orNull ?: "lianamapper"
                // a PKCS12 keystore, which keytool makes by default, has one password for the file and the key
                keyPassword = providers.environmentVariable("LIANA_MAPPER_KEY_PASSWORD").orNull ?: password
            }
        }
    }

    androidResources {
        // The languages of the app itself. The libraries bring theirs for dozens more, and Android would take such
        // a language of the phone for a supported one: the app would be in English (values/) where the next
        // language of the phone is Russian, with a few texts of the libraries in a third one.
        localeFilters += listOf("en", "ru")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            // plain JVM tests against the stubbed android.jar: android.util.Log and the like return defaults
            isReturnDefaultValues = true
        }
    }

    lint {
        // lint is run by hand (./gradlew :app:lintDebug); NewApi stays an error there
        abortOnError = false
        error += "NewApi"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":base"))
    // The implementations of the interfaces of :base; bound in one place, core/AppGraph.kt
    implementation(project(":recon"))
    implementation(project(":vision"))
    implementation(project(":capture"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    implementation(libs.okhttp)
    // JsonElement API only: the serialization compiler plugin is not applied
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // the end-to-end tests render and decode full camera frames
    maxHeapSize = "1g"
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
