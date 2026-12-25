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
    }
}

rootProject.name = "LianaMapper"

// Pure Kotlin (JVM) modules, unit-tested on the host:
include(":base")    // shared maths types, data model and the interfaces the other modules implement
include(":recon")   // multi-view reconstruction: camera poses and LED positions from decoded stations
include(":vision")  // LED codes, decoding of camera frames, the synthetic garland, map file formats
include(":capture") // the capture session: drives the unit and the camera through the interfaces of :base
// The Android application: UI, camera, sensors, network
include(":app")
