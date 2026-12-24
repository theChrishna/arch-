pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
                // Only fetch kadb's spake2-java dependency from JitPack
                includeGroup("com.github.Flyfish233")
            }
        }
    }
}

rootProject.name = "InstantHotspot"

include(":core-protocol")
include(":hotspot-helper")
include(":adb-engine")
include(":ble-service")
include(":app")
