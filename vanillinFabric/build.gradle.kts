plugins {
    id("multiloader-platform")

    id("net.fabricmc.fabric-loom") version ("1.20.2")
}

evaluationDependsOn(siblingProjectPath("common"))

base {
    archivesName = "vanillate-fabric"
}

val commonVanillinResources: Configuration = configurations.create("commonVanillinResources") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")

    implementation("net.fabricmc:fabric-loader:${fabricLoaderVersion}")

    compileOnly("net.fabricmc.fabric-api:fabric-api:${fabricApiVersion}")

    compileOnly("net.caffeinemc:sodium-fabric-api:${sodiumVersion}")
    compileOnly("net.caffeinemc:sodium-fabric:${sodiumVersion}")

    commonVanillinResources(project(path = siblingProjectPath("common"), configuration = "commonVanillinResources"))
}

sharedCompileDependencies(polytoneCompileVersion)

sourceSets {
    named("main") {
        compileShared(this, "vanillin")
        // Provided at runtime by CrankShaft, which Vanillate requires.
        val engine = engineClasses("fabric")
        compileClasspath += engine
        runtimeClasspath += engine
    }
}

loom {
    mixin {
        useLegacyMixinAp = false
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