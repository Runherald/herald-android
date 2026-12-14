plugins {
    id("com.android.library") version "9.5.3" apply false
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 compiles Kotlin itself; this only picks the Kotlin version (the Compose compiler must match it).
    // 2.2 (AGP 9.5's own); the libraries are compiled for Kotlin 2.0 below, so apps on Kotlin 1.9 or later can read them.
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
    id("com.google.gms.google-services") version "4.4.2" apply false
}

// JitPack publishing: each Android library publishes its release AAR plus a sources jar.
// group and version come from gradle.properties; JitPack overrides version with the git tag.
subprojects {
    plugins.withId("com.android.library") {
        apply(plugin = "maven-publish")
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            publishing { singleVariant("release") { withSourcesJar() } }
            // AGP 9 would otherwise require apps to compile against our compileSdk (36); 35 is enough for the API.
            defaultConfig { aarMetadata { minCompileSdk = 35 } }
        }
        // Kotlin 2.0 metadata and API, with the 2.0 standard library: a host app's compiler reads one version ahead.
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension> { coreLibrariesVersion = "2.0.21" }
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            compilerOptions {
                languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
                apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
            }
        }
        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications { create<MavenPublication>("release") { from(components["release"]) } }
            }
        }
    }
}
