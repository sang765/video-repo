pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.UsagiApp")
            }
        }
    }
}

rootProject.name = "usanami-plugins"

// Prefer the sibling Unm-Tsuki checkout when developing locally.
// Pass -PuseJitPackTsuki=true (or build without the sibling repo) to resolve the published artifact instead.
if (file("../Unm-Tsuki").exists() && !gradle.startParameter.projectProperties.containsKey("useJitPackTsuki")) {
    includeBuild("../Unm-Tsuki") {
        dependencySubstitution {
            substitute(module("com.github.UsagiApp:Unm-Tsuki")).using(project(":"))
        }
    }
}
