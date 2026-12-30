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
        // Ad mediation partners (used only by the "mediation" flavour); each repository may only serve its own groups.
        exclusiveContent {
            forRepository { maven("https://artifact.bytedance.com/repository/pangle") }
            filter { includeGroup("com.pangle.global") }
        }
        exclusiveContent {
            forRepository { maven("https://dl-maven-android.mintegral.com/repository/mbridge_android_sdk_oversea") }
            filter { includeGroupByRegex("com\\.mbridge\\.msdk.*") }
        }
        exclusiveContent {
            forRepository { maven("https://cboost.jfrog.io/artifactory/chartboost-ads/") }
            filter { includeGroup("com.chartboost"); includeGroup("com.iab.omid.library") }
        }
    }
}
rootProject.name = "AngsuranKu"
include(":app")
