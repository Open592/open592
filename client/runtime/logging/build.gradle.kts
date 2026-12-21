import org.gradle.api.tasks.Exec

dependencies {}

val repoRoot = rootProject.projectDir.parentFile
val generatedBuildInfoDir = layout.buildDirectory.dir("generated/resources/build-info")
val buildInfoPropertiesFile = generatedBuildInfoDir.map {
    it.file("META-INF/open592/build-info.properties")
}

val generateBuildInfo = tasks.register<Exec>("generateBuildInfo") {
    workingDir = repoRoot
    outputs.file(buildInfoPropertiesFile)
    outputs.upToDateWhen { false }
    commandLine(
        "node",
        repoRoot.resolve("scripts/build-info.ts").absolutePath,
        "--format",
        "properties",
        "--out",
        buildInfoPropertiesFile.get().asFile.absolutePath,
    )
}

sourceSets.named("main") {
    resources.srcDir(generatedBuildInfoDir)
}

tasks.named("processResources") {
    dependsOn(generateBuildInfo)
}
