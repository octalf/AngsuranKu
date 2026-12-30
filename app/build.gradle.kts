plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The shell APK that the builder app patches on-device. It must stay free of
// androidx/library dependencies so the manifest has no providers or permissions
// that embed the application id (those would collide between generated apps).
android {
    namespace = "com.freehtmltoapk.shell"
    compileSdk = 36

    defaultConfig {
        // Placeholders below are rewritten by the on-device ManifestPatcher.
        applicationId = "com.billing.octalfapp"
        minSdk = 24
        targetSdk = 36
        versionCode = 6
        versionName = "1.0.0"
    }

    // "lite" stays dependency-free (tiny apps); "ads" adds Google Mobile Ads + UMP consent;
    // "mediation" is "ads" plus Google's official adapters for 10 partner ad networks.
    // "liteBilling" / "adsBilling" add Google Play Billing (FreeApp.billing), so only apps that sell carry it.
    // Mediation always has billing: a second 24 MB mediation shell would cost far more than the library (~0.1 MB).
    // "push": "nopush" is every shell as before (no push code, no extra permissions); "fcm" adds
    // Firebase Cloud Messaging push (FreeApp.push), only for apps that turn Notifications on. Mediation + push
    // is not offered (filtered out below), so there are four push shells: template[-ads][-billing]-push.
    flavorDimensions += listOf("monetization", "push")
    productFlavors {
        create("lite") { dimension = "monetization" }
        create("ads") { dimension = "monetization" }
        create("mediation") { dimension = "monetization" }
        create("liteBilling") { dimension = "monetization" }
        create("adsBilling") { dimension = "monetization" }
        create("nopush") { dimension = "push" }
        create("fcm") {
            dimension = "push"
            // Firebase ships its own consumer keep rules; this file only silences what we left out on purpose.
            proguardFile("proguard-fcm.pro")
        }
    }
    sourceSets {
        getByName("lite") { java.srcDirs("src/nobilling/java") }
        getByName("ads") { java.srcDirs("src/nobilling/java") }
        getByName("liteBilling") { java.srcDirs("src/lite/java", "src/billing/java") }
        // Same ads code and manifest as "ads"; only the dependencies (and billing) differ.
        getByName("adsBilling") {
            java.srcDirs("src/ads/java", "src/billing/java")
            manifest.srcFile("src/ads/AndroidManifest.xml")
        }
        getByName("mediation") {
            java.srcDirs("src/ads/java", "src/billing/java")
            manifest.srcFile("src/ads/AndroidManifest.xml")
        }
        // src/nopush and src/fcm are the push flavours' own (default) folders. The no-ads push shells also drop
        // WorkManager's foreground service if a library brings it (src/litePush); the ads ones keep it like the ads shells.
        maybeCreate("liteFcm").manifest.srcFile("src/litePush/AndroidManifest.xml")
        maybeCreate("liteBillingFcm").manifest.srcFile("src/litePush/AndroidManifest.xml")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    packaging {
        resources.excludes += listOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin")
    }
    androidResources {
        // Keep res/ paths readable so the patcher can find and replace launcher icons.
        noCompress += listOf("png")
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// Push with ad mediation is not offered yet: no mediation + push shell is ever built.
androidComponents {
    beforeVariants { v ->
        if (v.productFlavors.contains("monetization" to "mediation") && v.productFlavors.contains("push" to "fcm")) v.enable = false
    }
}

dependencies {
    // Pure-Java barcode decoding for FreeApp.scanCode() (no manifest entries, R8-shrunk).
    implementation("com.google.zxing:core:3.5.3")
    // Document-start scripts so the bridge exists before a remote page's own scripts run (WebView 101+).
    implementation("androidx.webkit:webkit:1.12.1")
    // Google Play in-app review dialog for FreeApp.review().
    implementation("com.google.android.play:review:2.0.2")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM unit tests (RemoteUpdateTest); the app uses Android's own.
    testImplementation("org.json:json:20240303")
    // AssetCipherTest round-trips the packer's encryptor (apkcore AssetProtector) against the shell's reader.
    // testImplementation(project(":apkcore"))
    // Google Play Billing for FreeApp.billing (in-app products and subscriptions), only in the shells that sell.
    for (flavor in listOf("liteBilling", "adsBilling", "mediation")) "${flavor}Implementation"("com.android.billingclient:billing:9.1.0")
    for (flavor in listOf("ads", "mediation", "adsBilling")) {
        // GMA Next-Gen SDK (replaces the legacy com.google.android.gms:play-services-ads). minSdk 24 / compileSdk 34+.
        "${flavor}Implementation"("com.google.android.libraries.ads.mobile.sdk:ads-mobile-sdk:1.7.0")
        "${flavor}Implementation"("com.google.android.ump:user-messaging-platform:3.2.0")
        // Next-Gen adapters still carry a transitive dep on legacy play-services-ads; keep it out so only
        // the Next-Gen SDK is on the classpath (one ad stack, no duplicate MobileAds).
        configurations.named("${flavor}Implementation").configure {
            exclude(group = "com.google.android.gms", module = "play-services-ads")
            exclude(group = "com.google.android.gms", module = "play-services-ads-lite")
        }
    }
    // "mediation" bundles every partner adapter that ships a release built and tested against GMA Next-Gen 1.7.0
    // (googleads-mobile-android-mediation CHANGELOGs, 2026-12-13): Unity, AppLovin, Meta, Pangle, InMobi, Liftoff.
    // Adapters whose newest Next-Gen release is only tested against 1.6.0/1.4.0 (ironSource, Moloco, Mintegral,
    // DT Exchange, Chartboost) are left out until they publish a 1.7.0 build — the ads/* flavours exclude the
    // legacy play-services-ads, so an adapter not compiled against Next-Gen would miss classes at runtime. Which
    // network actually serves an ad is still decided by the AdMob account's mediation groups, not the app. Each
    // adapter pulls its own network SDK transitively; Unity Ads is listed explicitly as Google's doc requires.
    "mediationImplementation"("com.google.ads.mediation:unity:4.22.0.0")
    "mediationImplementation"("com.unity3d.ads:unity-ads:4.22.0")
    "mediationImplementation"("com.google.ads.mediation:applovin:13.7.1.0")
    "mediationImplementation"("com.google.ads.mediation:facebook:6.22.1.0")
    "mediationImplementation"("com.google.ads.mediation:pangle:8.4.0.6.0")
    "mediationImplementation"("com.google.ads.mediation:inmobi:11.6.0.0")
    "mediationImplementation"("com.google.ads.mediation:vungle:7.8.1.0")
    // Firebase Cloud Messaging (FreeApp.push), push shells only (OneSignal removed 2026-11-12). The line AppMint
    // ships (firebase-messaging 23.4.0 / firebase-common 20.4.2), the same as the builder's own push.
    "fcmImplementation"("com.google.firebase:firebase-messaging:23.4.0") {
        // Firebase's Firelog/BigQuery delivery-metrics uploader. FCM declares it optional
        // (FirebaseMessagingRegistrar: Dependency.optional(TransportFactory)) and only uses it when
        // delivery_metrics_exported_to_big_query_enabled is set; without it there are no datatransport
        // services/receivers in the manifest. transport-api (the TransportFactory interface) stays.
        exclude(group = "com.google.firebase", module = "firebase-datatransport")
        exclude(group = "com.google.android.datatransport", module = "transport-backend-cct")
        exclude(group = "com.google.android.datatransport", module = "transport-runtime")
        exclude(group = "androidx.appcompat")
    }
    constraints {
        "fcmImplementation"("com.google.firebase:firebase-messaging") { version { strictly("23.4.0") } }
        "fcmImplementation"("com.google.firebase:firebase-common") { version { strictly("20.4.2") } }
    }
}
