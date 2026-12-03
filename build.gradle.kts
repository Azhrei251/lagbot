plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "com.azhapps.lagbot"
version = "2.0.0-alpha"

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // Discord (wrapped behind com.azhapps.lagbot.discord interfaces)
    implementation(libs.jda)
    implementation(libs.jda.ktx)
    implementation(libs.jdave.api)
    runtimeOnly(libs.jdave.native.linux.x64)
    runtimeOnly(libs.jdave.native.linux.arm64)
    runtimeOnly(libs.jdave.native.win.x64)
    runtimeOnly(libs.jdave.native.darwin)

    // HTTP (slskd client + yt-dlp downloader)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.kotlin.logging)
    runtimeOnly(libs.logback.classic)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.ktor.client.mock)
}

kotlin {
    // JDAVE uses the Foreign Function & Memory API and needs Java 25.
    jvmToolchain(25)
}

application {
    mainClass.set("com.azhapps.lagbot.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "lagbot",
            "Implementation-Version" to project.version,
        )
    }
}

tasks.test {
    useJUnitPlatform()
}
