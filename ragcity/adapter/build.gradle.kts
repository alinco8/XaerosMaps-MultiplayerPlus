plugins {
    alias(libs.plugins.kotlin)
}

val serverRoot = file(providers.gradleProperty("minecraftServerDir").get())

repositories {
    mavenCentral()
}

dependencies {
    compileOnly(files("../../core/build/libs/core-0.1.0.jar"))
    compileOnly(files(providers.gradleProperty("upstreamJar").get()))
    compileOnly(files(providers.gradleProperty("unifiedJar").get()))
    compileOnly(files(serverRoot.resolve("versions/26.3/server-26.3.jar")))
    compileOnly(fileTree(serverRoot.resolve("libraries")) { include("**/*.jar") })
}

kotlin {
    jvmToolchain(25)
}

tasks.compileKotlin {
    source("../../src/main/kotlin/dev/alinco8/xmmp/io/TilePayloadCodec.kt")
    source("../../src/main/kotlin/dev/alinco8/xmmp/server/XMMPServer.kt")
}
