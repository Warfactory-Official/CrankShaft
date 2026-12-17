package dev.engine_room.flywheel.iris;

#if MC >= 26.4
import dev.engine_room.flywheel.iris.compile.GuestBindless;
#endif
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
#if MC < 26.4
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
#endif
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;

/**
 * Guest program resources whose engine storage blocks bind per draw from {@link DrawUniforms#uniformBuffers()}
 * instead of resolving to pack buffer objects. {@link #getLayout()}, which Iris consults only for pack buffers, omits
 * them; on Vulkan they leave the frame heap for {@link #EXTERNAL_SET}.
 */
public final class GuestProgramSamplers extends ProgramSamplers {
    /**
     * Vulkan: the set of the engine storage blocks, at their own bindings offset by {@link #EXTERNAL_FIRST_BINDING}.
     * 26.4: the guest's pushed {@link GuestBindless#STORAGE_SET}; before, Iris's pushed per-draw set, past its draw
     * resources.
     */
    public static final int EXTERNAL_SET =
            #if MC >= 26.4 GuestBindless.STORAGE_SET #else SamplerHeapLayout.DRAW_DESCRIPTOR_SET #endif;
    public static final int EXTERNAL_FIRST_BINDING = #if MC >= 26.4 0 #else VulkanHeapLayout.DRAW_BUFFER_BINDING #endif;
    private static final ThreadLocal<Set<String>> PATCHING = new ThreadLocal<>();
    private final Set<String> external;
    private final ShaderResourceLayout packLayout;

    public GuestProgramSamplers(PackSamplers pack, ShaderResourceLayout layout, Set<String> external) {
        super(pack, layout);
        this.external = external;
        packLayout = new ShaderResourceLayout(layout.uniformBufferSize(), layout.uniforms(),
                layout.descriptors().stream().filter(descriptor -> !external(external, descriptor)).toList(),
                layout.pushUniforms());
    }

    public static boolean external(Set<String> external, ShaderResourceLayout.Descriptor descriptor) {
        return descriptor.kind() == ShaderResourceLayout.Kind.STORAGE_BUFFER && external.contains(descriptor.name());
    }

    /**
     * Engine storage blocks of the guest program being patched on this thread; {@code null} for any other program.
     */
    public static @Nullable Set<String> patching() {
        return PATCHING.get();
    }

    public PatchedShader patch(String name, Map<PatchShaderType, String> sources, DrawUniforms uniforms,
                               ColorAttachmentPlan.@Nullable Program outputs) {
        PATCHING.set(external);
        try {
            return TransformPatcher.patchProgram(name, sources, this, uniforms, outputs);
        } finally {
            PATCHING.remove();
        }
    }

    @Override
    public ShaderResourceLayout getLayout() {
        return packLayout;
    }
}
