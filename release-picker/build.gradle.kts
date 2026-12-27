import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// release-picker: release-name parsing, ranking, the "Watch" pick and release groups for torrent apps (README.md).
// Plain Kotlin/JVM, no Android: JVM tests cover all of it, and any Android app can use the jar.

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `maven-publish`
}

val pickerGroup = "io.github.shikaban33"
val pickerArtifact = "release-picker"
val pickerVersion: String = providers.gradleProperty("releasePicker.version").getOrElse("0.1.0-SNAPSHOT")

group = pickerGroup
version = pickerVersion

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // :release-picker:test (JUnit 4)
    testImplementation(libs.junit)
}

// ── Publishing: GitHub Packages ──────────────────────────────────────────────
// ./gradlew :release-picker:publishMavenPublicationToGitHubPackagesRepository -PreleasePicker.version=0.1.0
// Credentials: GITHUB_ACTOR / GITHUB_TOKEN, or gpr.user / gpr.key in ~/.gradle/gradle.properties. Never in the repo.

publishing {
    publications {
        register<MavenPublication>("maven") {
            groupId = pickerGroup
            artifactId = pickerArtifact
            version = pickerVersion
            from(components["java"])
            pom {
                name.set("release-picker")
                description.set("Release-name parsing, ranking, the Watch pick (resolution, codec, HDR, safety, device decoders) and release groups for torrent apps")
                url.set("https://github.com/Shikaban33/project-packages/tree/main/release-picker")
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Shikaban33/project-packages")
            credentials {
                username = providers.environmentVariable("GITHUB_ACTOR").orElse(providers.gradleProperty("gpr.user")).orNull
                password = providers.environmentVariable("GITHUB_TOKEN").orElse(providers.gradleProperty("gpr.key")).orNull
            }
        }
    }
}
