package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.engine_room.flywheel.iris.compile.DhProgramVariant;
import dev.engine_room.flywheel.iris.compile.FarDhProgram;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Iris's opaque DH program owns the retained-surface and static container variants, which its constructor builds
 * while {@link DhProgramVariant#building} names one.
 */
@Mixin(IrisDhProgram.class)
abstract class IrisLodFarMixin implements FarDhProgram.Owner {
    @Shadow
    @Final
    private DrawUniforms uniforms;
    @Unique
    private @Nullable FarDhProgram flywheel$far;

    // Variants replace DH's decoded vertex inputs in Iris's transformed stages, before its uniform patch.
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/transform/TransformPatcher;patchDHTerrain(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Lit/unimi/dsi/fastutil/objects/Object2ObjectMap;Ljava/util/Set;)Ljava/util/Map;"))
    private Map<PatchShaderType, String> flywheel$variantStages(String name, String vertex, String tessControl,
                                                                String tessEval, String geometry, String fragment,
                                                                Object2ObjectMap<?, ?> textures, Set<?> overrides,
                                                                Operation<Map<PatchShaderType, String>> original) {
        var stages = original.call(name, vertex, tessControl, tessEval, geometry, fragment, textures, overrides);
        var variant = DhProgramVariant.building();
        return variant == null ? stages : variant.stages(stages);
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/transform/WorldShaderTransformer;patchDhUniforms(Ljava/util/Map;Z)Ljava/util/Map;"))
    private Map<PatchShaderType, String> flywheel$variantUniforms(Map<PatchShaderType, String> sources,
                                                                  boolean shadow,
                                                                  Operation<Map<PatchShaderType, String>> original) {
        var patched = original.call(sources, shadow);
        var variant = DhProgramVariant.building();
        return variant == null ? patched : variant.uniforms(patched);
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/transform/WorldShaderTransformer;availableFormats(Ljava/util/List;)Ljava/util/Map;"))
    private Map<String, GpuFormat> flywheel$variantFormats(List<VertexFormat> formats,
                                                           Operation<Map<String, GpuFormat>> original) {
        var variant = DhProgramVariant.building();
        return original.call(variant == null ? formats : variant.formats(formats));
    }

    // The draw uniforms are registered by now; the resources take the variant's storage blocks.
    @WrapOperation(method = "<init>", at = @At(value = "NEW", target = "net/irisshaders/iris/samplers/ProgramSamplers"))
    private ProgramSamplers flywheel$variantResources(PackSamplers pack, ShaderResourceLayout layout,
                                                      Operation<ProgramSamplers> original) {
        var variant = DhProgramVariant.building();
        if (variant == null) return original.call(pack, layout);
        variant.register(uniforms);
        return variant.resources(pack, layout);
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/samplers/ProgramSamplers;finish()V"))
    private void flywheel$variantSamplers(ProgramSamplers resources, Operation<Void> original) {
        var variant = DhProgramVariant.building();
        if (variant != null) variant.register(resources);
        original.call(resources);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$buildFar(DHCompatInternal compat, IrisRenderingPipeline parent, ProgramSource source,
                                   boolean generic, boolean shadow, boolean translucent, CallbackInfo ci) {
        if (!generic && !shadow && !translucent && DhProgramVariant.building() == null) {
            flywheel$far = FarDhProgram.create((IrisDhProgram) (Object) this, compat, parent, source);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void flywheel$closeFar(CallbackInfo ci) {
        if (flywheel$far != null) flywheel$far.close();
    }

    @Override
    public @Nullable FarDhProgram flywheel$far() {
        return flywheel$far;
    }
}
