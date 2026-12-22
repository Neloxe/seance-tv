plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { targetCompatibility = JavaVersion.VERSION_17; sourceCompatibility = JavaVersion.VERSION_17 }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.sqlite:sqlite-bundled:2.6.2")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
