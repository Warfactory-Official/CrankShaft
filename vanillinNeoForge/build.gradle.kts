plugins {
    id("multiloader-platform")

    id("net.neoforged.moddev") version ("2.0.151")
}

evaluationDependsOn(siblingProjectPath("common"))

base {
    archivesName = "vanillate-neoforge"
}

val commonVanillinResources: Configuration = configurations.create("commonVanillinResources") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

val sodiumNeoforgeImplementation = neoforgeSodiumImplementation()

dependencies {
    compileOnly("net.caffeinemc:sodium-neoforge-api:${sodiumVersion}")
    compileOnly(sodiumNeoforgeImplementation)
    compileOnly("net.fabricmc:fabric-loader:${fabricLoaderVersion}") { isTransitive = false }

    commonVanillinResources(project(path = siblingProjectPath("common"), configuration = "commonVanillinResources"))
}

sharedCompileDependencies(polytoneNeoforgeCompileVersion)

sourceSets {
    named("main") {
        compileShared(this, "vanillin")
        // Provided at runtime by CrankShaft, which Vanillate requires.
        val engine = engineClasses("neoforge")
        compileClasspath += engine
        runtimeClasspath += engine
    }
}

neoForge {
    version = neoVersion

    mods {
        create("vanillate") {
            sourceSet(sourceSets["main"])
        }
    }
}

tasks {
    jar {
        destinationDirectory.set(file(rootProject.layout.buildDirectory).resolve("mods/$minecraftVersion"))
    }

    processResources {
        from(commonVanillinResources)
    }
}