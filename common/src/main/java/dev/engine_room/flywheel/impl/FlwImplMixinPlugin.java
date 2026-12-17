package dev.engine_room.flywheel.impl;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;

public final class FlwImplMixinPlugin implements IMixinConfigPlugin {
    private static final boolean NEOFORGE_PRESENT = MixinMods.classPresent("net.neoforged.fml.loading.FMLLoader");
    #if MC < 26.3
    private static final String MIXIN_CHUNK_SECTIONS_TO_RENDER = "dev.engine_room.flywheel.impl.mixin.MixinChunkSectionsToRender";
    #endif
    // Mixins targeting game classes for a mod's sake.
    private static final String MIXIN_BETTER_BLOCK_ENTITIES = "dev.engine_room.flywheel.impl.mixin.visualmanage.BetterBlockEntitiesMixin";
    private static final String MIXIN_EMF = "dev.engine_room.flywheel.impl.mixin.Emf";
    private static final String MIXIN_DISTANT_HORIZONS = "dev.engine_room.flywheel.impl.mixin.Dh";
    // Compat with EMF 3.3.12 and earlier: model substitution moved from EMFManager to EMFModelHandler in 3.3.13.
    private static final boolean EMF_MODEL_HANDLER = MixinMods.classPresent("traben.entity_model_features.models.EMFModelHandler");

    #if MC < 26.4
    // Compat with Sodium 0.9.2 (26.2) and 0.9.3-beta.1 to beta.4 (26.3): each Legacy mixin replaces its successor
    // before Sodium's signature change (26.2: both in 0.9.4-beta.1; 26.3: camera uniform in beta.2, compilation
    // parameters in beta.5).
    private static final String MIXIN_SODIUM = "dev.engine_room.flywheel.impl.mixin.sodium.";
    private static final boolean SODIUM_CAMERA_UNIFORM = methodPresent(
            "net/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager", "update",
            "(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;"
                    + "Lnet/caffeinemc/mods/sodium/client/util/FogParameters;"
                    + "Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;)V");
    private static final boolean SODIUM_COMPILATION_PARAMETERS = MixinMods.classPresent(
            "net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer$ShaderCompilationParameters");

    private static boolean methodPresent(String owner, String name, String descriptor) {
        try (InputStream in = FlwImplMixinPlugin.class.getClassLoader().getResourceAsStream(owner + ".class")) {
            if (in == null) {
                return false;
            }
            var node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE);
            return node.methods.stream().anyMatch(method -> method.name.equals(name) && method.desc.equals(descriptor));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
    #endif

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return MixinMods.targetLoaded(targetClassName) && selects(mixinClassName);
    }

    private static boolean selects(String mixinClassName) {
        if (mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.SectionCompilerReceiverMixin")) {
            return !NEOFORGE_PRESENT;
        }
        #if MC < 26.3
        if (MIXIN_CHUNK_SECTIONS_TO_RENDER.equals(mixinClassName)) {
            return !MixinMods.loaded("sodium");
        }
        #endif
        switch (mixinClassName) {
            #if MC < 26.4
            case MIXIN_SODIUM + "UniformBufferManagerMixin":
                return SODIUM_CAMERA_UNIFORM;
            case MIXIN_SODIUM + "LegacyUniformBufferManagerMixin":
                return !SODIUM_CAMERA_UNIFORM;
            case MIXIN_SODIUM + "ShaderChunkRendererWarmupMixin":
                return SODIUM_COMPILATION_PARAMETERS;
            case MIXIN_SODIUM + "LegacyShaderChunkRendererWarmupMixin":
                return !SODIUM_COMPILATION_PARAMETERS;
            #endif
            case MIXIN_EMF + "ManagerMixin":
                return !EMF_MODEL_HANDLER;
            case MIXIN_EMF + "ModelHandlerMixin":
                return EMF_MODEL_HANDLER;
        }
        if (MIXIN_BETTER_BLOCK_ENTITIES.equals(mixinClassName)) {
            return MixinMods.loaded("betterblockentities");
        }
        if (mixinClassName.startsWith(MIXIN_EMF)) {
            return MixinMods.loaded("entity_model_features");
        }
        if (mixinClassName.startsWith(MIXIN_DISTANT_HORIZONS)) {
            return MixinMods.loaded("distanthorizons");
        }
        return true;
    }

    @Override
    public void onLoad(String _) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> _, Set<String> _) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String _, ClassNode _, String _, IMixinInfo _) {
    }

    @Override
    public void postApply(String _, ClassNode _, String _, IMixinInfo _) {
    }
}
