pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = uri("https://jitpack.io") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
        // JetBrains Compose Multiplatform (including Skiko native binaries for iOS).
        // Restrict this repository so unrelated dependencies do not query it.
        maven {
            url = uri("https://maven.pkg.jetbrains.space/public/p/compose/dev")
            content {
                includeGroupByRegex("org\\.jetbrains\\.compose.*")
                includeGroupByRegex("org\\.jetbrains\\.skiko.*")
            }
        }

        // Meta Wearables DAT 0.8.0 (com.meta.wearable:mwdat-*) is published on Maven Central and is
        // resolved from there, so this personal build needs no GitHub Packages credential. The
        // upstream GitHub Packages repository is kept behind an explicit opt-in.
        val localProps = java.util.Properties()
        val localPropsFile = rootDir.resolve("local.properties")
        if (localPropsFile.exists()) {
            localProps.load(localPropsFile.inputStream())
        }
        val githubToken = System.getenv("META_GITHUB_TOKEN")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }
            ?: localProps.getProperty("github_token")?.takeIf { it.isNotBlank() }
        if (!githubToken.isNullOrBlank() && localProps.getProperty("meta_dat_github_packages") == "true") {
            maven {
                url = uri("https://maven.pkg.github.com/facebook/meta-wearables-dat-android")
                credentials {
                    username = ""
                    password = githubToken
                }
            }
        }
    }
}
rootProject.name = "CyanBridgeManagerApp"
include(":app")
include(":shared")
include(":llama-runtime")

// HeyCyan Core - bundled as composite build for easy compilation
val heycyanCoreDir = file("../../heycyan-core")
if (heycyanCoreDir.exists()) {
    includeBuild(heycyanCoreDir)
}
