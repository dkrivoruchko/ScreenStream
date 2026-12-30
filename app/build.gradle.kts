import com.android.build.api.variant.BuildConfigField
import com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension
import com.google.gms.googleservices.GoogleServicesPlugin
import com.google.gms.googleservices.GoogleServicesTask

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.koin.compiler)
    alias(libs.plugins.googleServices)
    alias(libs.plugins.firebaseCrashlytics)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

android {
    signingConfigs {
        getByName("debug") {
            storeFile = file("../debug-key.jks")
            storePassword = "debug-key"
            keyAlias = "debug-key"
            keyPassword = "debug-key"
        }
        //SHA1: 89:5F:34:AB:7B:EB:6B:A0:65:4E:56:CB:E4:8D:E3:22:25:29:22:FD
        //SHA256: 67:80:30:DE:17:FD:A4:B8:B2:1D:9F:D3:57:0D:5C:FB:2D:57:86:7C:46:51:70:06:22:3D:7D:1F:B0:7F:39:AC
    }

    namespace = "info.dvkr.screenstream"
    compileSdk {
        version = release(rootProject.extra["compileSdkVersion"] as Int) {
            minorApiLevel = rootProject.extra["compileSdkMinorVersion"] as Int
        }
    }
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String
    ndkVersion = rootProject.extra["ndkVersion"] as String

    defaultConfig {
        applicationId = "info.dvkr.screenstream"
        minSdk = rootProject.extra["minSdkVersion"] as Int
        targetSdk = rootProject.extra["targetSdkVersion"] as Int
        versionCode = 46001
        versionName = "4.6.1"

        ndk.abiFilters.addAll(listOf("armeabi-v7a", "x86", "arm64-v8a", "x86_64"))
    }

    androidResources {
        generateLocaleConfig = true
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "2g"
            it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED")
            it.javaLauncher.set(
                javaToolchains.launcherFor {
                    languageVersion = JavaLanguageVersion.of(21)
                },
            )
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
//            baselineProfile.automaticGenerationDuringBuild = true
        }
    }

    flavorDimensions += "Default"
    productFlavors {
        create("FDroid") {
            configure<CrashlyticsExtension> {
                mappingFileUploadEnabled = false
            }
        }
        create("PlayStore") {
            configure<CrashlyticsExtension> {
                nativeSymbolUploadEnabled = true
            }
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "custom.config.*"
            excludes += "DebugProbesKt.bin"
        }
    }
}

androidComponents {
    onVariants(selector().withFlavor("Default", "PlayStore")) { variant ->
        val fields = checkNotNull(variant.buildConfigFields)
        if (variant.buildType == "debug") {
            val geography = providers.gradleProperty("umpGeography").orElse("OTHER").map { value ->
                require(value in setOf("EEA", "REGULATED_US_STATE", "OTHER")) { "umpGeography must be EEA, REGULATED_US_STATE or OTHER" }
                BuildConfigField("String", "\"$value\"", null)
            }
            fields.put("UMP_GEOGRAPHY", geography)

            // Local debug builds can run without Firebase configuration.
            tasks.named<GoogleServicesTask>("process${variant.name}GoogleServices") {
                missingGoogleServicesStrategy.set(GoogleServicesPlugin.MissingGoogleServicesStrategy.IGNORE)
            }
        } else {
            fields.put("UMP_GEOGRAPHY", BuildConfigField("String", "\"DISABLED\"", null))
        }
    }
}

configurations.configureEach {
    exclude(group = "com.google.android.gms", module = "play-services-ads")
    exclude(group = "com.google.android.gms", module = "play-services-ads-lite")
}

tasks.configureEach {
    if (name.startsWith("processFDroid") && name.endsWith("GoogleServices")) {
        enabled = false
    }
    if (name.contains("FDroid") && name.startsWith("injectCrashlytics")) {
        enabled = false
    }
}

dependencies {
    coreLibraryDesugaring(libs.android.tools.desugar)

    implementation(projects.analytics)
    implementation(projects.shared)
    implementation(projects.streaming.core)
    implementation(projects.streaming.mjpeg)
    implementation(projects.streaming.rtsp)
    implementation(projects.streaming.vnc)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.activity)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // Includes the fix for predictive back events dispatched to a disconnected input (b/515890298).
    implementation(libs.androidx.navigationevent.compose)
    implementation(libs.androidx.window.core)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.core)

    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.annotations)

    implementation(libs.kermit)

    "PlayStoreImplementation"(projects.streaming.webrtc)
    "PlayStoreImplementation"(projects.verifier)
    "PlayStoreImplementation"(libs.play.app.update)
    "PlayStoreImplementation"(libs.play.app.review)
    "PlayStoreImplementation"(libs.play.services.basement) {
        because("Play Services Basement 18.12.1 fixes NoClassDefFoundError and VerifyError crashes on older devices.")
    }
    "PlayStoreImplementation"(libs.ads.mobile.sdk)
    "PlayStoreImplementation"(libs.user.messaging.platform)
    constraints {
        addProvider("PlayStoreImplementation", libs.androidx.work.runtime) {
            because("The Ads SDK requests WorkManager 2.7.0 for offline pings. WorkManager 2.11.2 includes background networking fixes for Android 15 and later.")
        }
    }
    "PlayStoreImplementation"(platform(libs.firebase.bom))
    "PlayStoreImplementation"(libs.firebase.analytics)
    "PlayStoreImplementation"(libs.firebase.crashlytics.ndk)
    "PlayStoreImplementation"(libs.kermit.crashlytics)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
