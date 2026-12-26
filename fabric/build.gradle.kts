plugins {
    id("multiloader-platform")

    id("net.fabricmc.fabric-loom") version ("1.20.2")
    `maven-publish`
}

val quickPlay: String? = providers.gradleProperty("quickPlay").orNull
val vulkan = providers.gradleProperty("vk").isPresent
val vulkanValidation = providers.gradleProperty("vkvalidation").isPresent

evaluationDependsOn(siblingProjectPath("common"))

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
            artifactId = "crankshaft-fabric"
            version = project.version.toString()
            artifact(tasks.named("jar"))
            artifact(sourcesJar)
        }
    }
}

base {
    archivesName = "crankshaft-fabric"
}

val commonModResources: Configuration = configurations.create("commonModResources") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

dependencies {
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonMainResources"))
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonApiResources"))
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonLibResources"))
    commonModResources(project(path = siblingProjectPath("common"), configuration = "commonBackendResources"))
}

sourceSets {
    val main = getByName("main")
    val api = create("api")
    val lib = create("lib")
    val backend = create("backend")
    listOf(main, api, lib, backend).forEach(::compileShared)

    api.apply {
        compileClasspath += main.compileClasspath
        runtimeClasspath += main.runtimeClasspath
    }
    lib.apply {
        compileClasspath += main.compileClasspath + api.output
        runtimeClasspath += main.runtimeClasspath + api.output
    }
    backend.apply {
        compileClasspath += main.compileClasspath + api.output + lib.output
        runtimeClasspath += main.runtimeClasspath + api.output + lib.output
    }
    main.apply {
        compileClasspath += api.output + lib.output + backend.output
        runtimeClasspath += api.output + lib.output + backend.output
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")

    compileOnly("net.caffeinemc:sodium-fabric-api:${sodiumVersion}")
    compileOnly("net.caffeinemc:sodium-fabric:${sodiumVersion}")

    implementation("net.fabricmc:fabric-loader:${fabricLoaderVersion}")

    implementation("net.fabricmc.fabric-api:fabric-api:${fabricApiVersion}")

    include(project(siblingProjectPath("vanillinFabric")))

    include(project(siblingProjectPath("meshlet")))

    include(project(siblingProjectPath("iris")))

    localRuntime(project(siblingProjectPath("vanillinFabric")))

    localRuntime(project(siblingProjectPath("meshlet")))

    localRuntime(project(siblingProjectPath("iris")))

    if (project.hasProperty("iris")) {
        localRuntime("net.caffeinemc:sodium-fabric:${irisSodiumVersion}")
        localRuntime(irisDependency("fabric"))
    } else if (project.hasProperty("sodium")) {
        localRuntime("net.caffeinemc:sodium-fabric:${sodiumVersion}")
    }
}

sharedCompileDependencies(polytoneCompileVersion)
exportEngineClasses()

loom {
    accessWidenerPath.set(versionedModuleFile("src/main/resources/crankshaft.classtweaker"))

    mixin {
        useLegacyMixinAp = false
    }

    runs {
        named("client") {
            client()
            displayName = "Fabric/$minecraftVersion/Client"
            generateRunConfig = true
            runDirectory = file("run")
            quickPlay?.let { programArguments.addAll("--quickPlaySingleplayer", it) }
            if (vulkan) {
                programArguments.addAll("--graphicsBackend", "vulkan")
            }
            if (vulkanValidation) {
                programArguments.add("--vulkanValidation")
            }
        }
    }
}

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
}