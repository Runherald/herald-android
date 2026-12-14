plugins {
    id("com.android.library") version "9.5.3" apply false
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 compiles Kotlin itself; this only picks the Kotlin version (the Compose compiler must match it).
    // 2.2 (AGP 9.5's own): apps on Kotlin 2.1 or later can still read the SDK's classes.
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
        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications { create<MavenPublication>("release") { from(components["release"]) } }
            }
        }
    }
}
