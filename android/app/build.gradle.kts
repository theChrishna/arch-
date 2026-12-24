plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.instanthotspot.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.instanthotspot.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
            pickFirsts += setOf(
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
            )
        }
    }
}

val helperDex by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val copyHelperJarToAssets by tasks.registering(Copy::class) {
    from(helperDex)
    into(layout.projectDirectory.dir("src/main/assets"))
    rename { "ih_helper.jar" }
}

tasks.named("preBuild") {
    dependsOn(copyHelperJarToAssets)
}

dependencies {
    implementation(project(":core-protocol"))
    implementation(project(":adb-engine"))
    implementation(project(":ble-service"))
    helperDex(project(path = ":hotspot-helper", configuration = "helperDex"))

    val composeBom = platform("androidx.compose:compose-bom:2026.02.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
