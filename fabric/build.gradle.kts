import groovy.json.JsonSlurper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    java
}

/** Oldest Minecraft version supported by the Fabric mod; compiling against it verifies compatibility. */
val fabricMinecraftVersion = "26.1"
val mcCacheDir = layout.buildDirectory.dir("minecraft-$fabricMinecraftVersion")

abstract class PrepareMinecraftServerTask : DefaultTask() {
    @get:Input
    abstract val minecraftVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        val targetDir = outputDir.get().asFile
        val marker = targetDir.resolve(".done")
        val targetVersion = minecraftVersion.get()
        if (marker.isFile && marker.readText().trim() == targetVersion) {
            return
        }

        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
        fun fetchBytes(url: String): ByteArray {
            val request = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Ingot-Companion-Gradle")
                .GET()
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            check(response.statusCode() in 200..299) {
                "Download failed (${response.statusCode()}): $url"
            }
            return response.body()
        }

        val slurper = JsonSlurper()
        @Suppress("UNCHECKED_CAST")
        val manifest = slurper.parse(
            fetchBytes("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"),
        ) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val versions = manifest["versions"] as List<Map<String, Any?>>
        val entry = versions.firstOrNull { it["id"] == targetVersion }
            ?: error("Minecraft $targetVersion not found in Mojang's version manifest")

        @Suppress("UNCHECKED_CAST")
        val meta = slurper.parse(fetchBytes(entry["url"] as String)) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val serverDownload = ((meta["downloads"] as Map<String, Any?>)["server"] as Map<String, Any?>)
        val serverUrl = serverDownload["url"] as String
        val expectedSha1 = (serverDownload["sha1"] as String).lowercase()

        val bundlerBytes = fetchBytes(serverUrl)
        val actualSha1 = MessageDigest.getInstance("SHA-1").digest(bundlerBytes)
            .joinToString("") { "%02x".format(it) }
        check(actualSha1 == expectedSha1) {
            "SHA-1 mismatch for Minecraft $targetVersion server jar: expected $expectedSha1, got $actualSha1"
        }

        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        targetDir.mkdirs()
        val bundlerFile = targetDir.resolve("minecraft-server-$targetVersion.jar")
        bundlerFile.writeBytes(bundlerBytes)

        val libsDir = targetDir.resolve("libs").apply { mkdirs() }
        ZipFile(bundlerFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val zipEntry = entries.nextElement()
                if (zipEntry.isDirectory) {
                    continue
                }
                val name = zipEntry.name
                val isBundledJar = (name.startsWith("META-INF/versions/") || name.startsWith("META-INF/libraries/")) &&
                    name.endsWith(".jar")
                if (!isBundledJar) {
                    continue
                }
                val outFile = libsDir.resolve(name.removePrefix("META-INF/")).canonicalFile
                check(outFile.toPath().startsWith(libsDir.canonicalFile.toPath())) {
                    "Refusing path outside libs directory: $name"
                }
                outFile.parentFile.mkdirs()
                zip.getInputStream(zipEntry).use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        bundlerFile.delete()
        marker.writeText(targetVersion)
    }
}

val prepareMinecraftServer = tasks.register<PrepareMinecraftServerTask>("prepareMinecraftServer") {
    minecraftVersion.set(fabricMinecraftVersion)
    outputDir.set(mcCacheDir)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    dependsOn(prepareMinecraftServer)
}

dependencies {
    implementation(project(":common"))
    compileOnly(libs.sponge.mixin)
    compileOnly(
        fileTree(mcCacheDir.map { it.dir("libs") }) {
            include("**/*.jar")
            builtBy(prepareMinecraftServer)
        },
    )
}

tasks.processResources {
    val modVersion = project.version.toString()
    inputs.property("version", modVersion)
    filesMatching("fabric.mod.json") {
        filter { line -> line.replace("\${version}", modVersion) }
    }
}

tasks.jar {
    archiveFileName.set("ingot-companion-fabric.jar")
    dependsOn(":common:classes")
    from(project(":common").the<SourceSetContainer>()["main"].output)
    from(rootProject.file("LICENSE")) {
        into("META-INF")
    }
}
