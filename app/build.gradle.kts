plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.yosei.pad"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.yosei.pad.immersive"
        minSdk = 29
        targetSdk = 35
        versionCode = 40
        versionName = "0.9.36-pad.2-immersive.4-test32"
    }

    signingConfigs {
        val storePath = System.getenv("YOSEI_RELEASE_STORE_FILE")
        if (!storePath.isNullOrBlank() && file(storePath).exists()) {
            create("release") {
                storeFile = file(storePath)
                storePassword = System.getenv("YOSEI_RELEASE_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("YOSEI_RELEASE_KEY_ALIAS") ?: "yosei-pad"
                keyPassword = System.getenv("YOSEI_RELEASE_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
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
            isReturnDefaultValues = true
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = false
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    val composeBom = platform("androidx.compose:compose-bom:2026.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val verifyProjectInvariants by tasks.registering(Exec::class) {
    group = "verification"
    description = "Enforces Yosei Pad mandatory architectural & hidden-bug invariants."
    workingDir = rootDir
    commandLine("python3", "scripts/check-invariants.py")
}

tasks.named("check") {
    dependsOn(verifyProjectInvariants)
}
