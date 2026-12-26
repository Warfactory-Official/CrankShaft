package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.irisshaders.iris.opengl.GlLooseUniforms;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout.Uniform;
import net.irisshaders.iris.pipeline.transform.Std140Type;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;

@Mixin(GlLooseUniforms.class)
abstract class GlLooseUniformBindingsMixin {
    @Shadow
    protected abstract void upload(String name, Std140Type type, int dimension, int offset, ByteBuffer data, MemoryStack stack);

    @Unique private Map<String, Uniform> flywheel$drawLayout;
    @Unique private List<Entry<String, Uniform>> flywheel$drawEntries;
    @Unique private Map<String, Uniform> flywheel$frameLayout;
    @Unique private Set<String> flywheel$excluded;
    @Unique private List<Entry<String, Uniform>> flywheel$frameEntries;

    // ShaderResourceLayout freezes these maps. Each GL program owns its uploader and the draw
    // uniforms take precedence over the same names in the current frame layout.
    @WrapMethod(method = "upload(Ljava/util/Map;Ljava/nio/ByteBuffer;Ljava/util/Set;)V")
    private void flywheel$uploadFrame(Map<String, Uniform> uniforms, ByteBuffer data, Set<String> excluded,
                                      Operation<Void> _) {
        if (flywheel$frameLayout != uniforms || flywheel$excluded != excluded) {
            var entries = new ArrayList<Entry<String, Uniform>>(uniforms.size());
            for (var entry : uniforms.entrySet()) {
                if (!excluded.contains(entry.getKey())) entries.add(entry);
            }
            flywheel$frameEntries = entries;
            flywheel$frameLayout = uniforms;
            flywheel$excluded = excluded;
        }
        flywheel$uploadLoose(flywheel$frameEntries, data);
    }

    @WrapMethod(method = "upload(Ljava/util/Map;Ljava/nio/ByteBuffer;)V")
    private void flywheel$uploadDraw(Map<String, Uniform> uniforms, ByteBuffer data, Operation<Void> _) {
        if (flywheel$drawLayout != uniforms) {
            flywheel$drawEntries = List.copyOf(uniforms.entrySet());
            flywheel$drawLayout = uniforms;
        }
        flywheel$uploadLoose(flywheel$drawEntries, data);
    }

    @Unique
    private void flywheel$uploadLoose(List<Entry<String, Uniform>> entries, ByteBuffer data) {
        try (var stack = MemoryStack.stackPush()) {
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                var uniform = entry.getValue();
                upload(entry.getKey(), uniform.type(), 0, uniform.offset(), data, stack);
            }
        }
    }
}
