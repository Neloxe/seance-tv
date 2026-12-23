import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}

val version = providers.gradleProperty("seance.version").get()
// Clé des versions officielles : Android n'accepte une mise à jour que signée par la même. Absente, la clé de débogage la remplace.
val signature = file(System.getProperty("user.home") + "/.seance/signature-tv.keystore")

// Service du foyer, lu dans local.properties qui reste hors du dépôt. Absent : l'app fonctionne sans foyer.
val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }
fun setting(name: String): String = providers.gradleProperty(name).orNull ?: local.getProperty(name) ?: ""

android {
    namespace = "tv.seance"
    compileSdk = 36
    defaultConfig {
        applicationId = "tv.seance"
        minSdk = 26
        targetSdk = 36
        versionCode = version.split(".").let { (major, minor) -> major.toInt() * 1000 + minor.toInt() }
        versionName = version
        // Aux essais seulement : -Pseance.tmdb=http://10.0.2.2:8099/3
        buildConfigField("String", "TMDB_API", "\"${providers.gradleProperty("seance.tmdb").getOrElse("https://api.themoviedb.org/3")}\"")
        buildConfigField("String", "HOME_URL", "\"${setting("seance.foyer.url")}\"")
        buildConfigField("String", "HOME_KEY", "\"${setting("seance.foyer.cle")}\"")
        // Signée d'une autre clé, l'app ne pourrait pas installer les versions officielles : elle ne les cherche pas.
        buildConfigField("String", "UPDATES", "\"${if (signature.exists()) providers.gradleProperty("seance.updates").getOrElse("") else ""}\"")
        // Toutes les télés Android sont en ARM ; arm64 seul alourdirait moins, mais beaucoup de clés HDMI tournent en 32 bits.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    signingConfigs {
        getByName("debug") { if (signature.exists()) storeFile = signature }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging { resources.excludes += "META-INF/*" }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.9.0")
    implementation("androidx.media3:media3-session:1.9.0")
    implementation("androidx.media3:media3-ui:1.9.0")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.work:work-runtime:2.11.0")
}
