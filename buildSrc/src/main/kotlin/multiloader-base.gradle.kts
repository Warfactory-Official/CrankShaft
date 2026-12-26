import mov.movblock.tenon.gradle.TenonExtension

plugins {
    id("java-library")
    id("idea")
    id("mov.movblock.tenon")
}

// Version nodes share project names; module-specific groups keep their Gradle component identities distinct.
// Published loader coordinates are assigned explicitly by their publications.
group = "dev.engine_room.${parent!!.name}"
version = versionString

java.toolchain.languageVersion = JavaLanguageVersion.of(25)

val tenon = extensions.getByType<TenonExtension>()
val loader = project.parent!!.name
tenon.compilerVersion.set(tenonVersion)
// :common compiles nowhere itself; FABRIC gives its sources one consistent view in the editor.
tenon.symbols.set(listOf("MC=${project.minecraftVersion}",
    if (loader == "fabric" || loader == "vanillinFabric" || loader == "common") "FABRIC" else "!FABRIC",
    if (loader == "neoforge" || loader == "vanillinNeoForge") "NEOFORGE" else "!NEOFORGE"))
tenon.relocations.set(rootProject.file("tenon.relocations"))
tenon.access {
    enabled.set(true)
    mixins.set(true)
    if (loader == "neoforge" || loader == "vanillinNeoForge") {
        platform.set("neoforge")
        accessTransformers.from(project.versionedRootFile("neoforge", "src/main/resources/META-INF/accesstransformer.cfg"))
        accessTransformers.from(project.versionedRootFile("neoforge", "src/main/resources/META-INF/crankshaft-access.cfg"))
    } else {
        platform.set("fabric")
        accessWideners.from(project.versionedRootFile("common", "crankshaft.classtweaker"))
    }
}
tenon.macros {
    enabled.set(true)
    omit.set(true)
}
tenon.inject {
    enabled.set(true)
}
sourceSets.configureEach {
    val sourceSetName = name
    // The first layer is the node's own default source directory.
    val javaLayers = project.sourceLayers(sourceSetName, "java")
    val resourceLayers = project.sourceLayers(sourceSetName, "resources")
    javaLayers.drop(1).forEach(java::srcDir)
    resourceLayers.drop(1).forEach(resources::srcDir)
    java.excludeShadowedSources(javaLayers)
    resources.excludeShadowedSources(resourceLayers)
    val sourceResources = resources
    tasks.named<ProcessResources>(processResourcesTaskName) { mergeMixinConfigs(sourceResources) }

    val aliasRoots = project.aliasSourceRoots(sourceSetName)
    if (project.parent!!.name == "common" && sourceSetName in listOf("lib", "backend", "main")) {
        java.srcDir(project.rootProject.file("common/src/${sourceSetName}Aliases/java"))
    }
    tenon.sourceSet(this) { declarations.from(aliasRoots) }
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.add("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
}

tasks.withType<GenerateModuleMetadata>().configureEach {
    enabled = false
}

tasks.withType<ProcessResources>().configureEach {
    inputs.properties(modMetadataProperties)
    filesMatching(listOf("fabric.mod.json", "META-INF/neoforge.mods.toml", "pack.mcmeta")) {
        expand(modMetadataProperties)
    }
}

repositories {
    maven("https://maven.fabricmc.net/")
    maven("https://maven.neoforged.net/releases/")
    maven("https://repo.warfactory.co/releases")
    maven("https://repo.warfactory.co/snapshots")
    maven("https://maven.caffeinemc.net/releases/")
    exclusiveContent {
        forRepository {
            maven {
                name = "Modrinth"
                url = uri("https://api.modrinth.com/maven")
            }
        }
        filter {
            includeGroup("maven.modrinth")
        }
    }
}

idea {
    module {
        isDownloadJavadoc = true
        isDownloadSources = true
    }
}
