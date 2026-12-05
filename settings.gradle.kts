import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform

rootProject.name = "dsh-studio-for-jetbrains"

pluginManagement {
    repositories {
        // Serve plugin artifacts through the JetBrains cache redirector first and keep the
        // portal as a fallback.
        maven("https://cache-redirector.jetbrains.com/plugins.gradle.org/m2")
        maven("https://cache-redirector.jetbrains.com/repo1.maven.org/maven2")
        gradlePluginPortal()
    }
    plugins {
        id("org.jetbrains.kotlin.jvm") version "2.4.21"
    }
}

plugins {
    // The platform settings plugin declares the IntelliJ Platform dependency notations.
    id("org.jetbrains.intellij.platform.settings") version "2.19.0"
}

dependencyResolutionManagement {
    repositories {
        // Resolve Maven Central artifacts through the JetBrains cache redirector.
        intellijPlatform {
            defaultRepositories()
        }
        maven("https://cache-redirector.jetbrains.com/repo1.maven.org/maven2")
    }
}
