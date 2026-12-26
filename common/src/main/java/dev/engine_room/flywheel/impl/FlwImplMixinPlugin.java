package dev.engine_room.flywheel.impl;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
#if MC >= 26.4
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
#endif
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;

public final class FlwImplMixinPlugin implements IMixinConfigPlugin {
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
        #if MC >= 26.4
        if (mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.ChunkSectionInfoMixin")
                || mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.LevelRendererSectionDrawMixin")
                || mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.RenderSectionDrawMixin")
                || mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.SectionCommandStorageMixin")
                || mixinClassName.equals("dev.engine_room.flywheel.impl.mixin.SectionInfoStorageMixin")) {
            return !MixinMods.loaded("sodium");
        }
        #elif MC < 26.3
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
    public void preApply(String _, ClassNode owner, String mixin, IMixinInfo _) {
        #if MC >= 26.4
        if (mixin.equals("dev.engine_room.flywheel.impl.mixin.AttachmentListMixin")) {
            replaceAttachmentMapping(owner);
        }
        #endif
    }

    #if MC >= 26.4
    // Redirecting toList() alone still builds the stream and its map stage. Leave the source list and
    // the original method reference on the stack for a single call with the same List result.
    private static void replaceAttachmentMapping(ClassNode owner) {
        boolean encoder = owner.name.endsWith("/FrontendCommandEncoder");
        String methodName = encoder ? "createRenderPass" : "<init>";
        String accessor = encoder ? "textureView" : "texture";
        String source = encoder ? "com/mojang/renderpearl/api/commands/RenderPassDescriptor$Attachment"
                : "com/mojang/renderpearl/api/textures/GpuTextureView";
        for (var method : owner.methods) {
            if (!method.name.equals(methodName)) continue;
            var code = method.instructions;
            for (var instruction : code) {
                if (!(instruction instanceof MethodInsnNode stream) || !stream.owner.equals("java/util/List")
                        || !stream.name.equals("stream")) continue;
                if (!(stream.getNext() instanceof InvokeDynamicInsnNode mapper)
                        || !(mapper.bsmArgs[1] instanceof Handle reference)
                        || !reference.getOwner().equals(source) || !reference.getName().equals(accessor)) continue;
                if (!(mapper.getNext() instanceof MethodInsnNode map) || !map.owner.equals("java/util/stream/Stream")
                        || !map.name.equals("map") || !(map.getNext() instanceof MethodInsnNode collect)
                        || !collect.owner.equals(map.owner) || !collect.name.equals("toList")) continue;

                code.remove(stream);
                code.remove(map);
                code.set(collect, new MethodInsnNode(Opcodes.INVOKESTATIC, owner.name, "flywheel$mapAttachments",
                        "(Ljava/util/List;Ljava/util/function/Function;)Ljava/util/List;", false));
                return;
            }
        }
        throw new IllegalStateException("Missing attachment mapping in " + owner.name + "." + methodName);
    }
    #endif

    @Override
    public void postApply(String _, ClassNode _, String _, IMixinInfo _) {
    }
}
