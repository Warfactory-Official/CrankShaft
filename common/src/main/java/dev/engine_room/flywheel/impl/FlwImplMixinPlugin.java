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
    private static final boolean NEOFORGE_PRESENT = classPresent("net.neoforged.fml.loading.FMLLoader");
    #if MC < 26.3
    private static final String MIXIN_CHUNK_SECTIONS_TO_RENDER = "dev.engine_room.flywheel.impl.mixin.MixinChunkSectionsToRender";
    private static final boolean SODIUM_PRESENT = classPresent(
            "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
    #endif
    private static final String MIXIN_BETTER_BLOCK_ENTITIES = "dev.engine_room.flywheel.impl.mixin.visualmanage.BetterBlockEntitiesMixin";
    private static final boolean BETTER_BLOCK_ENTITIES_PRESENT = classPresent(
            "betterblockentities.client.render.immediate.blockentity.extentions.BlockEntityExt");
    private static final String MIXIN_LAMBDYNLIGHTS = "dev.engine_room.flywheel.impl.mixin.LambDynLightsAccessor";
    private static final boolean LAMBDYNLIGHTS_PRESENT = classPresent("dev.lambdaurora.lambdynlights.LambDynLights");
    private static final String MIXIN_POLYTONE = "dev.engine_room.flywheel.impl.mixin.Polytone";
    private static final boolean POLYTONE_PRESENT = classPresent("net.mehvahdjukaar.polytone.Polytone");
    private static final String MIXIN_EMF = "dev.engine_room.flywheel.impl.mixin.Emf";
    private static final boolean EMF_PRESENT = classPresent("traben.entity_model_features.EMFManager");
    // Compat with EMF 3.3.12 and earlier: model substitution moved from EMFManager to EMFModelHandler in 3.3.13.
    private static final boolean EMF_MODEL_HANDLER = classPresent("traben.entity_model_features.models.EMFModelHandler");
    private static final String MIXIN_VOXY = "dev.engine_room.flywheel.impl.mixin.Voxy";
    private static final boolean VOXY_PRESENT = classPresent("me.cortex.voxy.client.core.NormalRenderPipeline");
    private static final String MIXIN_DISTANT_HORIZONS = "dev.engine_room.flywheel.impl.mixin.Dh";
    private static final boolean DISTANT_HORIZONS_PRESENT = classPresent(
            "com.seibel.distanthorizons.core.api.internal.ClientApi");
    // src/dh compiled against DH before and after 3.3.5, whose render definitions renamed RenderParams.
    private static final String MIXIN_DH_334 = "dev.engine_room.flywheel.impl.mixin.dh334.";
    private static final String MIXIN_DH_335 = "dev.engine_room.flywheel.impl.mixin.dh335.";
    private static final boolean DH_RENDER_DEFINITIONS = classPresent(
            "com.seibel.distanthorizons.core.render.RenderParam");

    // Compat with Sodium 0.9.2 (26.2) and 0.9.3-beta.1 to beta.4 (26.3): each Legacy mixin replaces its successor
    // before Sodium's signature change (26.2: both in 0.9.4-beta.1; 26.3: camera uniform in beta.2, compilation
    // parameters in beta.5).
    private static final String MIXIN_SODIUM = "dev.engine_room.flywheel.impl.mixin.sodium.";
    private static final boolean SODIUM_CAMERA_UNIFORM = methodPresent(
            "net/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager", "update",
            "(Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;"
                    + "Lnet/caffeinemc/mods/sodium/client/util/FogParameters;"
                    + "Lnet/caffeinemc/mods/sodium/client/render/viewport/CameraTransform;)V");
    private static final boolean SODIUM_COMPILATION_PARAMETERS = classPresent(
            "net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer$ShaderCompilationParameters");

    private static boolean classPresent(String name) {
        return FlwImplMixinPlugin.class.getClassLoader().getResource(name.replace('.', '/') + ".class") != null;
    }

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

    @Override
    public boolean shouldApplyMixin(String _, String mixinClassName) {
        if (mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.SectionCompilerReceiverMixin")) {
            return !NEOFORGE_PRESENT;
        }
        #if MC < 26.3
        if (MIXIN_CHUNK_SECTIONS_TO_RENDER.equals(mixinClassName)) {
            return !SODIUM_PRESENT;
        }
        #endif
        switch (mixinClassName) {
            case MIXIN_SODIUM + "UniformBufferManagerMixin":
                return SODIUM_CAMERA_UNIFORM;
            case MIXIN_SODIUM + "LegacyUniformBufferManagerMixin":
                return !SODIUM_CAMERA_UNIFORM;
            case MIXIN_SODIUM + "ShaderChunkRendererWarmupMixin":
                return SODIUM_COMPILATION_PARAMETERS;
            case MIXIN_SODIUM + "LegacyShaderChunkRendererWarmupMixin":
                return !SODIUM_COMPILATION_PARAMETERS;
            case MIXIN_EMF + "ManagerMixin":
                return EMF_PRESENT && !EMF_MODEL_HANDLER;
            case MIXIN_EMF + "ModelHandlerMixin":
                return EMF_MODEL_HANDLER;
        }
        if (MIXIN_BETTER_BLOCK_ENTITIES.equals(mixinClassName)) {
            return BETTER_BLOCK_ENTITIES_PRESENT;
        }
        if (MIXIN_LAMBDYNLIGHTS.equals(mixinClassName)) {
            return LAMBDYNLIGHTS_PRESENT;
        }
        if (mixinClassName.startsWith(MIXIN_POLYTONE)) {
            return POLYTONE_PRESENT;
        }
        if (mixinClassName.startsWith(MIXIN_EMF)) {
            return EMF_PRESENT;
        }
        if (mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.DhLevelRendererMixin")) {
            return DISTANT_HORIZONS_PRESENT && !NEOFORGE_PRESENT;
        }
        if (mixinClassName.startsWith(MIXIN_DISTANT_HORIZONS)) {
            return DISTANT_HORIZONS_PRESENT;
        }
        if (mixinClassName.startsWith(MIXIN_DH_334)) {
            return DISTANT_HORIZONS_PRESENT && !DH_RENDER_DEFINITIONS;
        }
        if (mixinClassName.startsWith(MIXIN_DH_335)) {
            return DISTANT_HORIZONS_PRESENT && DH_RENDER_DEFINITIONS;
        }
        if (mixinClassName.startsWith(MIXIN_VOXY)) {
            return VOXY_PRESENT;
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
