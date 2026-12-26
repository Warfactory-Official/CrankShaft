plugins {
    id("multiloader-platform")

    id("net.neoforged.moddev") version ("2.0.151")
    `maven-publish`
}

val quickPlay: String? = providers.gradleProperty("quickPlay").orNull
val vulkan = providers.gradleProperty("vulkan").isPresent
val iris = providers.gradleProperty("iris").isPresent

evaluationDependsOn(siblingProjectPath("common"))

val sodiumNeoforgeImplementation = neoforgeSodiumImplementation()

val sourcesJar = tasks.register<Jar>("sourcesJar") {
    archiveClassifier = "sources"
    manifest.attributes("Source-Dialect" to "Tenon")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    for (set in listOf("main", "api", "lib", "backend")) from(sourceSets[set].allJava)
}
tenon.sourcesJar(sourcesJar, sourceSets["main"])

publishing {
    publications {
        create<MavenPublication>("mavenJar") {
            groupId = "dev.engine_room"
            artifactId = "crankshaft-neoforge"
            version = project.version.toString()
            artifact(tasks.named("jar"))
            artifact(sourcesJar)
        }
    }
}

base {
    archivesName = "crankshaft-neoforge"
}

evaluationDependsOn(siblingProjectPath("vanillinNeoForge"))

val commonModResources: Configuration = configurations.create("commonModResources") {
    isCanBeResolved = true
    isCanBeConsumed = false
}
val commonBackendResources: Configuration = configurations.create("commonBackendResources") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

dependencies {
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonMainResources"))
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonApiResources"))
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonLibResources"))
    // Tenon lowers a source set's accessor bindings in its own mixin configs.
    commonBackendResources(project(path = siblingProjectPath("common"), configuration = "commonBackendResources"))

    compileOnly("net.caffeinemc:sodium-neoforge-api:${sodiumVersion}")
    // Shared class metadata contains Fabric's CLASS-retained Environment annotation.
    compileOnly("net.fabricmc:fabric-loader:${fabricLoaderVersion}") { isTransitive = false }
    compileOnly(sodiumNeoforgeImplementation)

    jarJar(project(siblingProjectPath("vanillinNeoForge")))

    jarJar(project(siblingProjectPath("meshlet")))

    jarJar(project(path = siblingProjectPath("iris"), configuration = "neoforgeRuntimeElements"))

    if (iris) {
        runtimeOnly("net.caffeinemc:sodium-neoforge:${irisSodiumVersion}")
        runtimeOnly(irisDependency("neoforge"))
    } else if (project.hasProperty("sodium")) {
        runtimeOnly("net.caffeinemc:sodium-neoforge:${sodiumVersion}")
    }
}

sharedCompileDependencies(polytoneNeoforgeCompileVersion)

sourceSets {
    val main = getByName("main")
    listOf(main, create("api"), create("lib"), create("backend")).forEach(::compileShared)
}

neoForge {
    version = neoVersion
    accessTransformers.from(versionedModuleFile("src/main/resources/META-INF/accesstransformer.cfg"))
    validateAccessTransformers = true

    addModdingDependenciesTo(sourceSets["api"])
    addModdingDependenciesTo(sourceSets["lib"])
    addModdingDependenciesTo(sourceSets["backend"])

    runs {
        create("client") {
            client()
            ideName = "NeoForge/$minecraftVersion/Client"
            quickPlay?.let { programArguments.addAll("--quickPlaySingleplayer", it) }
            if (vulkan) {
                programArguments.addAll("--graphicsBackend", "vulkan")
            }
            // Iris custom passes replace native shader bindings; NeoForge's IDE validation still checks the
            // placeholder pipeline. The switch follows the name of the Minecraft rendering library.
            if (iris) {
                val validationProperty = when (minecraftVersion) {
                    "26.2" -> "disableGlValidation"
                    "26.3" -> "disableBlaze3DValidation"
                    else -> "disableRenderPearlValidation"
                }
                jvmArguments.add("-Dneoforge.$validationProperty=true")
            }
        }
    }

    mods {
        create("crankshaft") {
            sourceSet(sourceSets["main"])
            sourceSet(sourceSets["api"])
            sourceSet(sourceSets["lib"])
            sourceSet(sourceSets["backend"])
        }
        create("vanillate") {
            sourceSet(project(siblingProjectPath("vanillinNeoForge")).sourceSets["main"])
        }
    }
}

neoForge.runs.named("client") {
    taskBefore(tasks.named("prepareClientRun"))
}

dependencies {
    runtimeOnly(project(siblingProjectPath("meshlet")))
    runtimeOnly(project(path = siblingProjectPath("iris"), configuration = "neoforgeRuntimeElements"))
}

sourceSets {
    val api = getByName("api")
    val lib = getByName("lib")
    val backend = getByName("backend")
    val main = getByName("main")

    api.compileClasspath += main.compileClasspath

    lib.compileClasspath += main.compileClasspath + api.output
    lib.runtimeClasspath += api.output

    backend.compileClasspath += main.compileClasspath + api.output + lib.output
    backend.runtimeClasspath += api.output + lib.output

    main.compileClasspath += api.output + lib.output + backend.output
    main.runtimeClasspath += api.output + lib.output + backend.output
}

tenon.accessorMixins(tasks.named<Jar>("jar"), sourceSets["main"], sourceSets["backend"])

// Vanillate compiles against the classes, not the jar: the jar nests Vanillate's.
exportEngineClasses()

tasks {
    jar {
        from(sourceSets["api"].output)
        from(sourceSets["lib"].output)
        from(sourceSets["backend"].output)

        destinationDirectory.set(file(rootProject.layout.buildDirectory).resolve("mods/$minecraftVersion"))
    }

    processResources {
        from(commonModResources)
    }

    named<ProcessResources>("processBackendResources") {
        from(commonBackendResources)
    }
}