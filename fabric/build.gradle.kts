plugins {
    id("net.fabricmc.fabric-loom")
    java
}

val minecraftVersions = listOf(
    "26.4.1",
    "26.4",
    "26.3",
    "26.2",
    "26.1.2",
    "26.1.1",
    "26.1"
)

// 1.x values of -PminecraftVersion are meant for :fabric-1.21, so they're ignored here.
val minecraftVersion = providers.gradleProperty("minecraftVersion").orNull
    ?.takeUnless { it.startsWith("1.") }
    ?: "26.2"

base {
    archivesName.set("${project.property("archives_base_name")}-fabric-$minecraftVersion")
}

val fabricApiVersions = mapOf(
    "26.4.1" to "0.169.5+26.4.1",
    "26.4" to "0.169.5+26.4",
    "26.3" to "0.169.0+26.3",
    "26.2" to "0.161.1+26.2",
    "26.1.2" to "0.155.4+26.1.2",
    "26.1.1" to "0.145.4+26.1.1",
    "26.1" to "0.145.1+26.1"
)

// https://github.com/lucko/fabric-permissions-api/releases
// ^ github for the api

val permissionApiVersions = mapOf(
    "26.4.1" to "0.7.2",
    "26.4" to "0.7.2",
    "26.3" to "0.7.2",
    "26.2" to "0.7.2",
    "26.1.2" to "0.7.2",
    "26.1.1" to "0.7.2",
    "26.1" to "0.7.2"
)

// https://github.com/Patbox/TextPlaceholderAPI/releases
// ^ github for the api

val placeholderApiVersions = mapOf(
    "26.4.1" to "3.3.0+26.4",
    "26.4" to "3.3.0+26.4",
    "26.3" to "3.2.0+26.3",
    "26.2" to "3.0.0+26.1",
    "26.1.2" to "3.0.0+26.1",
    "26.1.1" to "3.0.0+26.1",
    "26.1" to "3.0.0+26.1"
)

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")

    implementation("net.fabricmc:fabric-loader:0.19.3")
    implementation("net.fabricmc.fabric-api:fabric-api:${fabricApiVersions.getValue(minecraftVersion)}")

    include(implementation("me.lucko:fabric-permissions-api:${permissionApiVersions.getValue(minecraftVersion)}")!!)
    include(implementation("eu.pb4:placeholder-api:${placeholderApiVersions.getValue(minecraftVersion)}")!!)
    include(implementation("org.postgresql:postgresql:42.7.15")!!)

    include(project(":common"))
    implementation(project(":common"))
}

tasks.processResources {
    inputs.properties(
        mapOf(
            "version" to project.version,
            "loader_version" to "0.19.3",
            "minecraft_version" to minecraftVersion
        )
    )

    filesMatching("fabric.mod.json") {
        expand(
            mapOf(
                "version" to project.version,
                "loader_version" to "0.19.3",
                "minecraft_version" to minecraftVersion
            )
        )
    }
}

tasks.register("buildAllVersions") {
    group = "build"
    description = "Builds the mod for all supported Minecraft versions."

    doLast {
        minecraftVersions.forEach { version ->
            println("======================================")
            println("Building Minecraft $version")
            println("======================================")

            val process = ProcessBuilder(
                "./gradlew",
                ":fabric:build",
                "-PminecraftVersion=$version"
            )
                .inheritIO()
                .start()

            val result = process.waitFor()

            if (result != 0) {
                throw GradleException("Build failed for Minecraft $version")
            }

            println("Finished Minecraft $version")
        }
    }
}