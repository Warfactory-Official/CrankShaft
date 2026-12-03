package dev.engine_room.flywheel.iris.experimental.mixin;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.engine_room.flywheel.iris.experimental.HeapGenerations;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import net.irisshaders.iris.vulkan.VulkanShaderCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.EnumMap;
import java.util.Map;

/**
 * Compat with Iris 1.12.1: shader libraries embed their heap's pipeline layout, but the backend-wide cache keys them
 * by sources and draw bindings alone, so a pack reload reused layouts of the closed heap. The heap's generation salts
 * the source hashes, which also key the libraries' pipeline libraries; stale entries age out through Iris's trimming.
 */
@Mixin(VulkanShaderCache.class)
abstract class ExperimentalVkShaderCacheMixin {
    @ModifyExpressionValue(method = "acquireLibrary", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;copyOf(Ljava/util/Map;)Ljava/util/Map;"))
    private Map<PatchShaderType, HashCode> flywheel$heapSources(Map<PatchShaderType, HashCode> sources,
                                                                @Local(argsOnly = true) VulkanSamplerHeap heap) {
        long generation = HeapGenerations.of(heap);
        var salted = new EnumMap<PatchShaderType, HashCode>(PatchShaderType.class);
        sources.forEach((stage, hash) -> salted.put(stage,
                Hashing.sha256().newHasher().putBytes(hash.asBytes()).putLong(generation).hash()));
        return Map.copyOf(salted);
    }
}
