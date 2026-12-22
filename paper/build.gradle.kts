plugins {
    java
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    implementation(project(":common"))
    compileOnly(libs.paper.api)
}

tasks.processResources {
    val pluginVersion = project.version.toString()
    inputs.property("version", pluginVersion)
    filesMatching("plugin.yml") {
        filter { line -> line.replace("\${version}", pluginVersion) }
    }
}

tasks.jar {
    archiveFileName.set("ingot-companion-paper.jar")
    dependsOn(":common:classes")
    from(project(":common").the<SourceSetContainer>()["main"].output)
    from(rootProject.file("LICENSE")) {
        into("META-INF")
    }
}
