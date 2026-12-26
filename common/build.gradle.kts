plugins {
    id("multiloader-base")
    id("java-library")

    id("net.fabricmc.fabric-loom") version ("1.20.2")
}

base {
    archivesName = "crankshaft-common"
}

sourceSets {
    val main = getByName("main")
    val api = create("api")
    val lib = create("lib")
    val backend = create("backend")
    val vanillin = create("vanillin")

    api.apply {
        java {
            compileClasspath += main.compileClasspath
        }
    }

    lib.apply {
        java {
            compileClasspath += main.compileClasspath
            compileClasspath += api.output
        }
    }

    backend.apply {
        java {
            compileClasspath += main.compileClasspath
            compileClasspath += api.output
            compileClasspath += lib.output
        }
    }

    main.apply {
        java {
            compileClasspath += api.output
            compileClasspath += lib.output
            compileClasspath += backend.output
        }
    }

    vanillin.apply {
        java {
            compileClasspath += main.compileClasspath
            compileClasspath += api.output
            compileClasspath += lib.output
            compileClasspath += main.output
        }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")

    compileOnly("net.caffeinemc:sodium-fabric-api:${sodiumVersion}")
    compileOnly("net.caffeinemc:sodium-fabric:${sodiumVersion}")
    compileOnly("net.fabricmc:fabric-loader:${fabricLoaderVersion}")
    compileOnly("net.fabricmc.fabric-api:fabric-api:${fabricApiVersion}")
}
sharedCompileDependencies(polytoneCompileVersion)

// Source and resource holder: each loader project compiles the shared source sets (compileShared).
tasks.withType<JavaCompile>().configureEach { enabled = false }

loom {
    accessWidenerPath.set(versionedModuleFile("crankshaft.classtweaker"))

    mixin {
        useLegacyMixinAp = false
    }
}

fun exportSourceSetSources(name: String, sourceSet: SourceSet) {
    val configuration = configurations.create("${name}Sources") {
        isCanBeResolved = false
        isCanBeConsumed = true
    }

    val compileTask = tasks.register<Copy>(sourceSet.getTaskName("process", "sources")) {
        from(sourceSet.allSource)
        into(file(project.layout.buildDirectory).resolve("sources").resolve(sourceSet.name))
    }.get()
    artifacts.add(configuration.name, compileTask.destinationDir) {
        builtBy(compileTask)
    }
}

fun exportSourceSetResources(name: String, sourceSet: SourceSet) {
    val configuration = configurations.create("${name}Resources") {
        isCanBeResolved = false
        isCanBeConsumed = true
    }

    val compileTask = tasks.getByName<ProcessResources>(sourceSet.processResourcesTaskName)
    compileTask.apply {
        exclude("**/README.txt")
        exclude("/*.classtweaker")
    }

    artifacts.add(configuration.name, compileTask.destinationDir) {
        builtBy(compileTask)
    }
}

fun exportSourceSet(name: String, sourceSet: SourceSet) {
    exportSourceSetSources(name, sourceSet)
    exportSourceSetResources(name, sourceSet)
}

exportSourceSet("commonMain", sourceSets["main"])
exportSourceSet("commonApi", sourceSets["api"])
exportSourceSet("commonLib", sourceSets["lib"])
exportSourceSet("commonBackend", sourceSets["backend"])
exportSourceSet("commonVanillin", sourceSets["vanillin"])

tasks.jar { enabled = false }