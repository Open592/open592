plugins {
    application
}

application {
    mainClass.set("org.open592.pipeline.PipelineMain")
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-Dsun.java2d.noddraw=true",
    )
}

dependencies {
    api(project(":runtime:applet"))
    api(project(":runtime:logging"))
    api(project(":runtime:pack200"))
    api(project(":runtime:platform"))
    implementation("org.ow2.asm:asm:9.11.1")
    implementation("org.ow2.asm:asm-commons:9.11.1")
    implementation("org.ow2.asm:asm-tree:9.11.1")
    implementation("org.ow2.asm:asm-util:9.11.1")
    implementation("org.vineflower:vineflower:1.12.0")
    implementation("com.github.javaparser:javaparser-core:3.29.0")
    implementation("org.yaml:snakeyaml:2.4")
}

tasks.named<Test>("test") {
    maxHeapSize = "2g"
}
