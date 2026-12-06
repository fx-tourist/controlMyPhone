import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val versionPropsFile = file("version.properties")

fun getAutoVersionCode(): Int {
    val versionProps = Properties()
    if (versionPropsFile.exists()) {
        versionProps.load(FileInputStream(versionPropsFile))
    } else {
        versionProps["VERSION_CODE"] = "5"
    }

    var code = (versionProps["VERSION_CODE"] as? String)?.toIntOrNull() ?: 5

    val runTasks = gradle.startParameter.taskNames
    val isBuilding = runTasks.any { task ->
        task.contains("assemble", ignoreCase = true) ||
                task.contains("build", ignoreCase = true) ||
                task.contains("bundle", ignoreCase = true)
    }

    if (isBuilding) {
        code += 1
        versionProps["VERSION_CODE"] = code.toString()
        versionProps.store(FileOutputStream(versionPropsFile), null)
    }

    return code
}

val currentVersionCode = getAutoVersionCode()

android {
    namespace = "com.controlMyPhone"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.controlMyPhone"
        minSdk = 24
        targetSdk = 37
        versionCode = currentVersionCode
        versionName = "2.1.$currentVersionCode"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.kotlin_module"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)

    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.animation)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
