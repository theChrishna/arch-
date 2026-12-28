import java.io.File
import java.util.Properties

plugins {
    id("java-library")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

val sdkDir: String = run {
    val props = Properties()
    val localProps = rootProject.file("local.properties")
    if (localProps.exists()) {
        localProps.inputStream().use { props.load(it) }
    }
    props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("Android SDK path not found in local.properties or ANDROID_HOME")
}

val androidJar = File(sdkDir, "platforms/android-36/android.jar")
val d8Bin = File(sdkDir, "build-tools/36.0.0/d8")

dependencies {
    compileOnly(files(androidJar))
}

val dexOutputJar = layout.buildDirectory.file("dex/ih_helper.jar")

val buildHelperDexJar by tasks.registering(Exec::class) {
    dependsOn(tasks.named("compileJava"))
    val classesDir = layout.buildDirectory.dir("classes/java/main")
    val outFile = dexOutputJar.get().asFile
    inputs.dir(classesDir)
    outputs.file(outFile)
    executable = d8Bin.absolutePath
    doFirst {
        outFile.parentFile.mkdirs()
        if (outFile.exists()) outFile.delete()
        args = buildList {
            add("--min-api")
            add("26")
            add("--lib")
            add(androidJar.absolutePath)
            add("--output")
            add(outFile.absolutePath)
            addAll(
                classesDir.get().asFile.walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .map { it.absolutePath }
                    .sorted()
                    .toList()
            )
        }
    }
}

configurations {
    create("helperDex") {
        isCanBeConsumed = true
        isCanBeResolved = false
    }
}

artifacts {
    add("helperDex", dexOutputJar) {
        builtBy(buildHelperDexJar)
    }
}
