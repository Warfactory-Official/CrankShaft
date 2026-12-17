plugins {
    id("multiloader-base")
    id("java-library")

    id("net.fabricmc.fabric-loom") version ("1.20.2")
}

base {
    archivesName = "crankshaft-iris"
}

tenon.symbols.set(listOf("MC=$minecraftVersion", "FABRIC", "!NEOFORGE"))

val commonMainJava: Configuration =
    configurations.create("commonMainJava") { isCanBeResolved = true; isCanBeConsumed = false }
val commonApiJava: Configuration =
    configurations.create("commonApiJava") { isCanBeResolved = true; isCanBeConsumed = false }
val commonLibJava: Configuration =
    configurations.create("commonLibJava") { isCanBeResolved = true; isCanBeConsumed = false }
val commonBackendJava: Configuration =
    configurations.create("commonBackendJava") { isCanBeResolved = true; isCanBeConsumed = false }

dependencies {
    commonMainJava(project(path = siblingProjectPath("common"), configuration = "commonMainJava"))
    commonApiJava(project(path = siblingProjectPath("common"), configuration = "commonApiJava"))
    commonLibJava(project(path = siblingProjectPath("common"), configuration = "commonLibJava"))
    commonBackendJava(project(path = siblingProjectPath("common"), configuration = "commonBackendJava"))
}

sourceSets {
    named("main") {
        compileClasspath += commonMainJava
        compileClasspath += commonApiJava
        compileClasspath += commonLibJava
        compileClasspath += commonBackendJava
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")

    compileOnly("net.caffeinemc:sodium-fabric:${sodiumVersion}")
    compileOnly(irisDependency("fabric"))
    compileOnly("maven.modrinth:voxy:${voxyCompileVersion}")
    compileOnly("maven.modrinth:distanthorizons:${distantHorizonsVersion}") { isTransitive = false }
    compileOnly("io.github.douira:glsl-transformer:${glslTransformerVersion}")
    compileOnly("org.antlr:antlr4-runtime:${antlrRuntimeVersion}")

    compileOnly("org.jspecify:jspecify:1.0.0")

    compileOnly("io.github.llamalad7:mixinextras-common:${mixinExtrasVersion}")
    annotationProcessor("io.github.llamalad7:mixinextras-common:${mixinExtrasVersion}")
    compileOnly("net.fabricmc:sponge-mixin:${mixinVersion}")

    compileOnly("net.fabricmc:fabric-loader:${fabricLoaderVersion}")
}

// Shared Mixin bytecode follows the same version-specific NeoForge runtime as the common module.
configurations.named("compileClasspath") {
    resolutionStrategy.eachDependency {
        if (requested.group == "net.fabricmc" && requested.name == "sponge-mixin") {
            useVersion(mixinVersion)
        }
    }
}

loom {
    // Compile-time only: Iris's own AW/AT widens these at runtime, and this module is inert without Iris.
    accessWidenerPath.set(versionedModuleFile("iris.accesswidener"))

    mixin {
        useLegacyMixinAp = false
    }
}

tasks {
    jar {
        from(rootProject.file("LICENSE")) { into("META-INF") }
        from(sharedModuleFile("THIRD_PARTY_NOTICES")) { into("META-INF") }
    }
}

// Foreign-mod access requires loader-specific bytecode.
val neoforgeMain = sourceSets.create("neoforge") {
    java.setSrcDirs(sourceSets.main.get().java.srcDirs)
    resources.setSrcDirs(sourceSets.main.get().resources.srcDirs)
    java.excludeShadowedSources(sourceLayers("main", "java"))
    resources.excludeShadowedSources(sourceLayers("main", "resources"))
    compileClasspath += sourceSets.main.get().compileClasspath.filter {
        !it.name.startsWith("iris-") && !it.name.startsWith("sodium-fabric-")
    }
}
val sodiumNeoforgeImplementation = neoforgeSodiumImplementation()
dependencies {
    add(neoforgeMain.compileOnlyConfigurationName, irisDependency("neoforge"))
    add(neoforgeMain.compileOnlyConfigurationName, "net.caffeinemc:sodium-neoforge-api:${sodiumVersion}")
    add(neoforgeMain.compileOnlyConfigurationName, sodiumNeoforgeImplementation)
}

fun configureNeoForgeAccess(sourceSet: SourceSet) {
    tenon.sourceSet(sourceSet) {
        symbols.set(listOf("MC=$minecraftVersion", "!FABRIC", "NEOFORGE"))
        access {
            platform.set("neoforge")
            accessWideners.setFrom(emptyList<File>())
            accessTransformers.from(
                versionedRootFile("neoforge", "src/main/resources/META-INF/accesstransformer.cfg"),
                versionedRootFile("neoforge", "src/main/resources/META-INF/crankshaft-access.cfg")
            )
        }
    }
}
configureNeoForgeAccess(neoforgeMain)

val neoforgeJar = tasks.register<Jar>("neoforgeJar") {
    archiveClassifier = "neoforge"
    from(neoforgeMain.output)
    from(rootProject.file("LICENSE")) { into("META-INF") }
    from(sharedModuleFile("THIRD_PARTY_NOTICES")) { into("META-INF") }
}
configurations.create("neoforgeRuntimeElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(neoforgeJar)
}

tenon.accessorMixins(neoforgeJar, neoforgeMain)
