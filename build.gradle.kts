plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
}

val moduleMetadata = providers.fileContents(layout.projectDirectory.file("module/module.prop")).asText
val moduleVersion = moduleMetadata.map { contents ->
    contents.lineSequence().first { it.startsWith("version=") }.substringAfter("=")
}

tasks.register<Zip>("packageModule") {
    group = "build"
    description = "Build the Magisk/KernelSU module ZIP without modifying its source tree."
    from("module") {
        include("module.prop", "service.sh", "customize.sh", "uninstall.sh",
            "bin/pillarboxd", "META-INF/com/google/android/update-binary",
            "META-INF/com/google/android/updater-script")
        eachFile {
            permissions { unix(if (name == "module.prop" || name == "updater-script") "0644" else "0755") }
        }
    }
    archiveFileName.set(moduleVersion.map { "PillarBox-Module-$it.zip" })
    destinationDirectory.set(layout.projectDirectory.dir("dist"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
