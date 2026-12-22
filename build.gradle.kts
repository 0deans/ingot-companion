import java.security.MessageDigest

val requestedVersion = providers.gradleProperty("companionVersion")
    .orElse(providers.environmentVariable("COMPANION_VERSION"))
    .orElse(providers.gradleProperty("version"))
    .get()
    .trim()
    .removePrefix("v")

require(Regex("""^\d+\.\d+\.\d+([.-][\w.-]+)?$""").matches(requestedVersion)) {
    "Invalid companion version: $requestedVersion"
}

allprojects {
    group = "org.ingot.companion"
    version = requestedVersion

    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://maven.fabricmc.net/")
    }
}

subprojects {
    plugins.withType<JavaPlugin> {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(25))
            }
        }

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.compilerArgs.addAll(listOf("-Xlint:-deprecation", "-Xlint:-options"))
        }

        tasks.withType<Jar>().configureEach {
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
    }
}

val distDir = layout.projectDirectory.dir("dist")
val paperJar = project(":paper").layout.buildDirectory.file("libs/ingot-companion-paper.jar")
val fabricJar = project(":fabric").layout.buildDirectory.file("libs/ingot-companion-fabric.jar")

tasks.register("distJars") {
    group = "build"
    description = "Copies reproducible Paper and Fabric companion JARs into dist/ and writes SHA256SUMS.txt."
    dependsOn(":paper:jar", ":fabric:jar")
    inputs.files(paperJar, fabricJar)
    outputs.dir(distDir)

    doLast {
        val out = distDir.asFile
        out.mkdirs()
        val copied = listOf(paperJar.get().asFile, fabricJar.get().asFile).map { source ->
            val target = out.resolve(source.name)
            source.copyTo(target, overwrite = true)
            target
        }
        val sums = copied.joinToString("\n", postfix = "\n") { file ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            "$digest  ${file.name}"
        }
        out.resolve("SHA256SUMS.txt").writeText(sums, Charsets.UTF_8)
    }
}
