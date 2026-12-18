plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-library`
}

kotlin {
    jvmToolchain(17)
}

val sharedMeowssiahProfile = layout.projectDirectory.file("../../shared/config/meowssiah-profile.json")
val generatedExtensionResources = layout.buildDirectory.dir("generated/extensionResources")

val prepareExtensionResources by tasks.registering(Sync::class) {
    from(sharedMeowssiahProfile) {
        into("com/gggateway/gateway/extensions")
        rename { "default-meowssiah-profile.json" }
    }
    into(generatedExtensionResources)
}

sourceSets.named("main") {
    resources.srcDir(generatedExtensionResources)
}

tasks.named("processResources") {
    dependsOn(prepareExtensionResources)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.ktor:ktor-server-cio:3.3.3")
    implementation("io.netty:netty-codec-http2:4.1.141.Final")
    testImplementation(kotlin("test"))
}
