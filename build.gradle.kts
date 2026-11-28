plugins {
    `java-library`
}

group = property("group") as String
version = property("version") as String

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") {
        name = "papermc"
    }
}

// Target Minecraft version; override with e.g. -PmcVersion=26.1.2 -PpaperApi=26.1.2.build.74-stable -PapiVersion=26.1
val mcVersion = (findProperty("mcVersion") as String?) ?: "26.2"
val paperApi = (findProperty("paperApi") as String?) ?: "26.2.build.134-stable"
val pluginApiVersion = (findProperty("apiVersion") as String?) ?: "26.2"
// Java level to compile for: 25 for Paper 26.x; use -PjavaRelease=21 for Paper 1.21.x
val javaRelease = ((findProperty("javaRelease") as String?) ?: "25").toInt()

sourceSets {
    // The test probe (tests/probe) is built only into the probe jar, never the release jar.
    create("probe") {
        java.srcDir("tests/probe")
        compileClasspath += sourceSets.main.get().output + configurations.compileClasspath.get()
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApi")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(javaRelease)
}

tasks.processResources {
    val props = mapOf("version" to project.version, "apiVersion" to pluginApiVersion)
    inputs.properties(props)
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.jar {
    archiveBaseName.set("Archaeology")
    archiveClassifier.set("mc$mcVersion")
}

tasks.named("compileProbeJava") {
    dependsOn(tasks.named("compileJava"))
}

// Release jar plus the probe, for tests/run-probes.sh. The probe only runs when the server is started with -Darchaeology.probe.
tasks.register<Jar>("probeJar") {
    archiveBaseName.set("Archaeology")
    archiveClassifier.set("probe-mc$mcVersion")
    from(sourceSets.main.get().output)
    from(sourceSets["probe"].output)
}
