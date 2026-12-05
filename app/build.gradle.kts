import com.github.triplet.gradle.androidpublisher.ReleaseStatus
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.play.publisher)
}

/*
 * Signing and publishing secrets live in .env (gitignored, see .env.sample). ./gw exports it;
 * reading the file as well keeps a bare ./gradlew working. Without a keystore (a fresh clone, CI)
 * release falls back to debug signing so the project always builds; Play rejects such a bundle,
 * and ./scripts/check-keystore.sh verifies the real key before a release.
 */
val dotEnv =
    Properties().apply {
        rootProject
            .file(".env")
            .takeIf { it.isFile }
            ?.inputStream()
            ?.use { load(it) }
    }

// Quotes stripped as the shell does when ./gw sources .env, which Properties would keep.
fun env(key: String): String? =
    (
        System.getenv(key) ?: dotEnv
            .getProperty(key)
            ?.trim()
            ?.removeSurrounding("\"")
            ?.removeSurrounding("'")
    )?.takeIf { it.isNotBlank() }

val releaseKeystore = env("KEYSTORE_PATH")?.let(::file)?.takeIf { it.isFile }

play {
    // Uploads are opt-in: without a service account this stays inert rather than failing.
    val serviceAccount = env("PLAY_SERVICE_ACCOUNT_JSON")
    enabled.set(serviceAccount != null)
    if (serviceAccount != null) serviceAccountCredentials.set(file(serviceAccount))
    defaultToAppBundles.set(true)
    // Internal unless overridden (-Pplay.track=production), so a bare publish never goes public.
    track.set(providers.gradleProperty("play.track").orElse("internal"))
    // A Play app that was never published only takes drafts: -Pplay.releaseStatus=draft.
    releaseStatus.set(
        providers.gradleProperty("play.releaseStatus").map { ReleaseStatus.valueOf(it.uppercase()) }.orElse(ReleaseStatus.COMPLETED),
    )
}

android {
    namespace = "de.steppicrew.kerf"
    compileSdk {
        // 37.1 or later: current AndroidX (Compose 1.13) needs it.
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "de.steppicrew.kerf"
        minSdk = 29
        targetSdk = 37
        versionCode = 10
        versionName = "0.10.0"
        // The languages Kerf is translated into (res/xml/locales_config.xml lists the same).
        // Without this the APK also carries some eighty AndroidX translations it never shows.
        androidResources.localeFilters +=
            listOf(
                "en",
                "de",
                "es",
                "fr",
                "it",
                "pt-rBR",
                "nl",
                "pl",
                "tr",
                "ru",
                "ja",
                "ko",
                "zh-rCN",
                "zh-rTW",
                "hi",
                "in",
                "ar",
            )
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = env("KEYSTORE_PASSWORD")
                keyAlias = env("KEY_ALIAS")
                keyPassword = env("KEY_PASSWORD") ?: env("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8: shrinks code and resources; the libraries bring their own keep rules. The mapping
            // file goes to Play with the bundle (gradle-play-publisher), so stack traces stay readable.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:edit"))
    implementation(project(":core:mp4"))
    implementation(project(":core:mkv"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui.compose)
    implementation(libs.coroutines.android)
    implementation(libs.billing.ktx)
    constraints {
        // Play Billing's play-services pull in fragment 1.1.0, which Play flags as outdated.
        implementation(libs.fragment)
    }
    implementation(libs.datastore.preferences)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
}
