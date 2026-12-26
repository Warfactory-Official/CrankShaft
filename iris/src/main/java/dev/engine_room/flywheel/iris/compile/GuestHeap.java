package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.compile.HeapSupport;
import dev.engine_room.flywheel.backend.gl.GlCompat;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.vk.VkCaps;
#endif
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.iris.compile.patches.DeferredOitProfile;
import dev.engine_room.flywheel.iris.compile.patches.SortedBillboardBlend;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.iris.mixin.ProgramFallbackResolverAccessor;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.loading.ProgramId;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

#if MC >= 26.3 && MC < 26.4
import java.util.HashSet;
import java.util.List;
#endif
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whether the current pack's guest programs fit the device with the compute heap: {@link HeapSupport} for programs that
 * share their stages with a pack. Render thread.
 */
public final class GuestHeap {
    // Vertex storage blocks: instances, visible indices, draw commands, matrices, heap, light lookup and sections.
    private static final int VERTEX = 7;
    // The previous instances, matrices and heap, and the moved bits.
    private static final int HISTORY = 4;
    // The contract library's light lookup and sections in the fragment stage.
    private static final int FRAGMENT = 2;
    private static final Pattern COMMENT = Pattern.compile("//[^\\n]*|(?s:/\\*.*?\\*/)");
    // Captures the array sizes of the block's instance.
    private static final Pattern STORAGE_BLOCK = Pattern.compile(
            "\\bbuffer\\b(?:[^;{}()]++|\\([^()]*+\\))*+\\{[^{}]*+}[^;\\[]*+([^;]*+);");
    private static final Pattern ARRAY_SIZE = Pattern.compile("\\[\\s*(?:(\\d+)[uU]?\\s*|[^]]*)]");
    // A size that is no literal: above the block limit of any GL driver.
    private static final int UNKNOWN_SIZE = 1024;
    #if MC >= 26.3 && MC < 26.4
    // What else Iris pushes with a draw's storage blocks. Samplers: albedo, overlay, lightmap, normals, specular. Uniform
    // blocks: Iris's own, transforms, projection, fog, globals and lights; the guest's draw, embedding, render origin
    // and line frame.
    private static final int PUSHED = 5 + 10;
    private static final Pattern IMAGES = Pattern.compile("\\buniform\\b[^;{}]*?\\b[iu]?image\\w+\\s+([^;]+);");
    private static final Pattern UNIFORM_BLOCK = Pattern.compile("\\buniform\\s+\\w+\\s*\\{");
    #endif

    private static @Nullable ProgramSet checked;
    private static boolean fits;

    private GuestHeap() {
    }

    /**
     * Whether types reading structs have a case in {@code pipeline}'s merged programs, and its indirect guest compute.
     */
    public static boolean fits(IrisRenderingPipeline pipeline) {
        return fits(((ProgramFallbackResolverAccessor) ((IrisRenderingPipelineAccessor) pipeline).flywheel$resolver())
                .flywheel$programs());
    }

    public static boolean fits(ProgramSet programs) {
        if (programs != checked) {
            checked = programs;
            fits = HeapSupport.fits(VkContext.isVulkanHost() ? "flywheel:iris_vk_indirect" : "flywheel:iris_indirect",
                    limit(programs));
        }
        return fits;
    }

    /**
     * A pack can change under an engine, which keeps the answer it was created with: recreates it after another.
     */
    public static void require(IrisRenderingPipeline pipeline, boolean fits) {
        if (fits(pipeline) != fits) {
            Minecraft.getInstance().schedule(() -> Minecraft.getInstance().levelExtractor.allChanged());
        }
    }

    private static @Nullable String limit(ProgramSet programs) {
        String limit = null;
        for (var id : ProgramId.values()) {
            if (limit == null) limit = limit(programs, programs.get(id).orElse(null));
        }
        for (var program : ContractProgram.VALUES) {
            if (limit == null) limit = limit(programs, programs.flywheel$contractSource(program));
        }
        return limit;
    }

    private static @Nullable String limit(ProgramSet programs, @Nullable ProgramSource source) {
        if (source == null) return null;
        boolean velocity = source.getVertexSource().map(text -> text.contains(GuestShaders.VELOCITY)).orElse(false);
        int vertex = VERTEX + (velocity ? HISTORY : 0);
        #if MC >= 26.3
        if (VkContext.isVulkanHost()) {
            // GuestAlbedoTable's albedo sizes. The stages share a block's descriptor. The pack's own blocks, a deferred
            // adapter's among them, stay in Iris's update-after-bind heap, which these limits do not count.
            int storage = vertex + 1;
            String limit = HeapSupport.limit(storage, storage);
            if (limit != null) return limit;
            #if MC < 26.4
            // The motion block, then the pack's own.
            storage += PUSHED + (velocity ? 1 : 0) + packResources(source);
            #endif
            return VkCaps.limit("Push descriptors", storage, VkCaps.MAX_PUSH_DESCRIPTORS);
        }
        #endif
        // guest_indirect.vert, GuestAlbedoTable: texture handles and albedo sizes.
        if (GlCompat.SUPPORTS_BINDLESS_TEXTURES) vertex += 2;
        vertex += storageBlocks(source.getVertexSource());
        // GL counts a block once per stage. A deferred adapter's are in the fragment source it patched.
        int others = FRAGMENT + storageBlocks(source.getGeometrySource()) + storageBlocks(source.getTessControlSource())
                + storageBlocks(source.getTessEvalSource()) + storageBlocks(source.getFragmentSource());
        // sorted_billboard_gate.vert and sorted_billboard_blend.glsl.
        if (SortedBillboardBlend.enabled() && programs.flywheel$deferredOit() == DeferredOitProfile.ITERATION
                && ContractProgram.byName(source.getName()) == ContractProgram.GBUFFERS_UNLIT_TRANSLUCENT) {
            vertex++;
            others++;
        }
        return HeapSupport.limit(vertex, vertex + others);
    }

    // Each element of a block array counts.
    private static int storageBlocks(Optional<String> stage) {
        if (stage.isEmpty()) return 0;
        var blocks = STORAGE_BLOCK.matcher(COMMENT.matcher(stage.get()).replaceAll(" "));
        int count = 0;
        while (blocks.find()) {
            int elements = 1;
            var sizes = ARRAY_SIZE.matcher(blocks.group(1));
            while (sizes.find()) elements *= sizes.group(1) == null ? UNKNOWN_SIZE : Integer.parseInt(sizes.group(1));
            count += elements;
        }
        return count;
    }
    #if MC >= 26.3 && MC < 26.4

    // Images and uniform blocks, by name: a program shares them across its stages.
    private static int packResources(ProgramSource source) {
        var names = new HashSet<String>();
        for (var stage : List.of(source.getVertexSource(), source.getGeometrySource(), source.getFragmentSource())) {
            if (stage.isEmpty()) continue;
            var images = IMAGES.matcher(stage.get());
            while (images.find()) {
                for (String name : images.group(1).split(",")) names.add(name.strip());
            }
            var blocks = UNIFORM_BLOCK.matcher(stage.get());
            while (blocks.find()) names.add(blocks.group());
        }
        return names.size();
    }
    #endif
}
