import com.diffplug.gradle.spotless.SpotlessExtension
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension

plugins {
    id("com.diffplug.spotless") version "8.12.0" apply false
    id("net.ltgt.errorprone") version "5.2.0" apply false
}

val checkstyleVersion = "14.5.0"
val errorProneVersion = "2.54.0"
val junitBomVersion = "6.1.3"
val archUnitVersion = "1.5.1"

val projectVersion = rootProject.file("../VERSION").readText().trim()

subprojects {
    if (project.subprojects.isNotEmpty()) {
        return@subprojects
    }

    group = "org.open592"
    version = projectVersion

    apply(plugin = "java-library")
    apply(plugin = "checkstyle")
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "net.ltgt.errorprone")

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(27))
        }
    }

    dependencies {
        add("errorprone", "com.google.errorprone:error_prone_core:$errorProneVersion")
        add("testImplementation", platform("org.junit:junit-bom:$junitBomVersion"))
        add("testImplementation", "org.junit.jupiter:junit-jupiter")
        add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
        add("testImplementation", "com.tngtech.archunit:archunit-junit5:$archUnitVersion")
        if (project.path != ":lint-rules") {
            add("checkstyle", project(":lint-rules"))
        }
    }

    extensions.configure<CheckstyleExtension> {
        toolVersion = checkstyleVersion
        isIgnoreFailures = false
        maxWarnings = 0
        maxErrors = 0
        configFile = if (project.path == ":lint-rules") {
            rootProject.file("config/checkstyle/checkstyle-lint-rules.xml")
        } else {
            rootProject.file("config/checkstyle/checkstyle.xml")
        }
    }

    extensions.configure<SpotlessExtension> {
        java {
            eclipse().configFile(rootProject.file("config/formatter/eclipse-java-formatter.xml"))
            removeUnusedImports()
            importOrder()
            trimTrailingWhitespace()
            endWithNewline()
            lineEndings = com.diffplug.spotless.LineEnding.UNIX
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(27)
        options.compilerArgs.addAll(
            listOf(
                "-Xlint:all",
                "-Xlint:-serial",
                "-Werror",
            ),
        )
        options.errorprone {
            disableWarningsInGeneratedCode.set(true)
        }
    }

    tasks.withType<Checkstyle>().configureEach {
        if (project.path != ":lint-rules") {
            dependsOn(":lint-rules:jar")
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
