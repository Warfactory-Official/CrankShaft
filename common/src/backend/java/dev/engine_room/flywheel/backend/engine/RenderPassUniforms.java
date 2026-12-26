package dev.engine_room.flywheel.backend.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.compat.backend.UniformData;
import dev.engine_room.flywheel.compat.backend.UniformStorage;
import dev.engine_room.flywheel.compat.backend.UniformStorageOps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-frame UBO rings for RenderPass producers: per-draw-group packed material ({@code _FlwInstanceDraw}), render
 * origin ({@code _FlwRenderOrigin}), embedded-environment per-draw UBOs ({@code _FlwEmbed} / {@code _FlwEmbedDraw}).
 * Frame data is valid until the next {@link #beginFrame}. Indirect draw offsets are immutable and
 * shared across frames. One instance per draw manager.
 */
public final class RenderPassUniforms {
    // The uniform storage rounds the block to the device's min uniform-offset alignment,
    // so the small declared sizes are just the written-byte counts.
    private final UniformStorage<MaterialUniform> material = UniformStorageOps.create("flywheel:material", 64, 64);
    private final UniformStorage<RenderOriginUniform> renderOrigin = UniformStorageOps.create(
            "flywheel:render_origin", DynamicLights.UNIFORM_SIZE, 2);
    // Embedded-environment per-draw UBOs: instancing carries the composed pose/normal directly (mat4 + mat4 =
    // 128 B; + the previous pose for shaderpack motion vectors); indirect carries only the MultiDraw's draw-command
    // start offset (the matrix rides the SSBO).
    private final UniformStorage<EmbedUniform> embed = UniformStorageOps.create("flywheel:embed", 128, 16);
    private final UniformStorage<EmbedUniform> embedHistory = UniformStorageOps.create("flywheel:embed_history",
            192, 16);
    private static final int DRAW_OFFSETS_PER_PAGE = 64;
    private final Int2ObjectOpenHashMap<GpuBuffer> drawOffsetPages = new Int2ObjectOpenHashMap<>();
    private final int drawOffsetStride = Mth.roundToward(Integer.BYTES,
            RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment());
    private final UniformStorage<LineFrameUniform> lineFrame = UniformStorageOps.create(
            "flywheel:line_frame", FrameUniforms.size(), 2);

    // Per-frame reuse: each write flushes its mapped range (NV GPU copy). gl_instancing 150-mob lineup: 1420 -> 24
    // writes, 111 -> 138 fps.
    private final Int2ObjectOpenHashMap<GpuBufferSlice> materialSlices = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectOpenHashMap<GpuBufferSlice> embedDrawSlices = new Int2ObjectOpenHashMap<>();
    // Inner maps outlive the frame: few distinct guest tags.
    private final Map<DrawTags, Int2ObjectOpenHashMap<GpuBufferSlice>> taggedMaterialSlices = new HashMap<>();
    private @Nullable Matrix4f transformSnapshot;
    private @Nullable GpuBufferSlice transformSlice;
    private GpuBufferSlice renderOriginSlice;
    private @Nullable RenderOriginUniform staticOrigin;
    private GpuBufferSlice lineFrameSlice;
    private boolean usedEmbed;
    private boolean usedEmbedHistory;
    // Frame-constant glint/time inputs the material and instance vertex shaders read; written into every
    // _FlwInstanceDraw slice (the RenderPass port has no flywheel frame/options UBO -- see header.vsh).
    private float frameGlintSpeedOption;
    private float frameGlintStrengthOption;
    private FrameTime frameTime;
    private FrameTime previousFrameTime;

    /**
     * Rotate the rings for a new frame and write this frame's render origin and dynamic lights (constant across
     * every pass, so written once here and reused via {@link #renderOriginSlice}). Call once per frame, before any
     * pass.
     */
    public void beginFrame(Vec3i origin, boolean constantAmbientLight) {
        transformSlice = null;
        // Rotating a mapped ring records a fence. Only retire slots we actually wrote.
        if (!materialSlices.isEmpty() || !taggedMaterialSlices.isEmpty()) {
            material.endFrame();
            materialSlices.clear();
            taggedMaterialSlices.values().forEach(Int2ObjectOpenHashMap::clear);
        }
        if (usedEmbed) {
            embed.endFrame();
            usedEmbed = false;
        }
        if (usedEmbedHistory) {
            embedHistory.endFrame();
            usedEmbedHistory = false;
        }
        if (lineFrameSlice != null) {
            lineFrame.endFrame();
            lineFrameSlice = null;
        }
        updateOrigin(origin, constantAmbientLight);
        // Glint animation inputs, constant across the frame (upstream FrameUniforms.writeTime +
        // OptionsUniforms parity: Util.getMillis()/1000 + the glintSpeed accessibility option).
        frameGlintSpeedOption = Minecraft.getInstance().options.glintSpeed().get().floatValue();
        frameGlintStrengthOption = Minecraft.getInstance().options.glintStrength().get().floatValue();
        FrameTime time = new FrameTime(Util.getMillis() / 1000.0f, FrameUniforms.partialTick(),
                FrameUniforms.renderTicks(), FrameUniforms.renderSeconds(), FrameUniforms.gameMillis());
        previousFrameTime = frameTime == null ? time : frameTime;
        frameTime = time;
    }

    public GpuBufferSlice dynamicTransforms(Matrix4fc modelView) {
        // Vanilla retains the matrix for its last-write comparison. Keep the snapshot immutable
        // even when switching from a shadow pass to the main view in the same frame.
        if (transformSnapshot == null || !transformSnapshot.equals(modelView)) {
            transformSnapshot = new Matrix4f(modelView);
            transformSlice = null;
        }
        if (transformSlice == null) {
            transformSlice = RenderSystem.getDynamicUniforms().writeTransform(transformSnapshot);
        }
        return transformSlice;
    }

    private void updateOrigin(Vec3i origin, boolean constantAmbientLight) {
        var mc = Minecraft.getInstance();
        DynamicLights.collect(mc.gameRenderer.mainCamera().position());
        int ao = mc.options.ambientOcclusion().get() ? 1 : 0;
        int ambient = constantAmbientLight ? 1 : 0;
        boolean fixed = DynamicLights.isEmpty();
        if (fixed && staticOrigin != null && staticOrigin.ambientOcclusion == ao
                && staticOrigin.constantAmbientLight == ambient && staticOrigin.origin.equals(origin)) {
            return;
        }
        // Repeated draws can read the same slot until the last use is fenced, before the next write.
        renderOrigin.endFrame();
        if (fixed) {
            origin = new Vec3i(origin.getX(), origin.getY(), origin.getZ());
        }
        var uniform = new RenderOriginUniform(origin, ao, ambient);
        staticOrigin = fixed ? uniform : null;
        renderOriginSlice = renderOrigin.writeUniform(uniform);
    }

    public GpuBufferSlice renderOriginSlice() {
        return renderOriginSlice;
    }

    public GpuBufferSlice lineFrameSlice() {
        if (lineFrameSlice == null) lineFrameSlice = lineFrame.writeUniform(new LineFrameUniform());
        return lineFrameSlice;
    }

    /**
     * A UBO slice carrying {@code packedProperties} as {@code _flw_drawPackedMaterial.y}, plus this frame's
     * glint/time inputs (read by the material and instance vertex shaders).
     */
    public GpuBufferSlice material(int packedProperties) {
        return material(packedProperties, null);
    }

    /**
     * {@code tags} ride {@code _flw_drawPackedMaterial.x} and {@code _flw_drawItemTag} (shaderpack guests).
     */
    public GpuBufferSlice material(int packedProperties, @Nullable DrawTags tags) {
        Int2ObjectOpenHashMap<GpuBufferSlice> slices = tags == null ? materialSlices
                : taggedMaterialSlices.computeIfAbsent(tags, _ -> new Int2ObjectOpenHashMap<>());
        GpuBufferSlice slice = slices.get(packedProperties);
        if (slice == null) {
            slice = material.writeUniform(new MaterialUniform(tags == null ? 0 : tags.drawTag(), packedProperties,
                    frameGlintSpeedOption, frameGlintStrengthOption, tags == null ? 0 : tags.itemTag(), frameTime,
                    previousFrameTime));
            slices.put(packedProperties, slice);
        }
        return slice;
    }

    /**
     * Instancing embed: the composed pose/normal for one embedded draw ({@code _FlwEmbed}).
     */
    public GpuBufferSlice embed(Matrix4fc pose, Matrix3fc normal) {
        usedEmbed = true;
        return embed.writeUniform(new EmbedUniform(new Matrix4f(pose), new Matrix4f(normal), null));
    }

    /**
     * {@link #embed} followed by {@code previousPose} ({@code _flw_embedPosePrev}, shaderpack motion vectors).
     */
    public GpuBufferSlice embed(Matrix4fc pose, Matrix3fc normal, Matrix4fc previousPose) {
        usedEmbedHistory = true;
        return embedHistory.writeUniform(new EmbedUniform(new Matrix4f(pose), new Matrix4f(normal),
                new Matrix4f(previousPose)));
    }

    /**
     * Indirect embed: the MultiDraw's start offset into the draw-command buffer ({@code _FlwEmbedDraw}).
     */
    public GpuBufferSlice embedDraw(int baseDraw) {
        var slice = embedDrawSlices.get(baseDraw);
        if (slice != null) {
            return slice;
        }

        int first = baseDraw & -DRAW_OFFSETS_PER_PAGE;
        var page = drawOffsetPages.get(first);
        if (page == null) {
            // Initialize a complete aligned page once. No mapping or rewriting of in-flight uniforms.
            page = RenderSystem.getDevice().createBuffer(() -> "flywheel:embed_draw",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, (long) DRAW_OFFSETS_PER_PAGE * drawOffsetStride);
            try (var mapped = page.map(false, true)) {
                var data = mapped.data();
                for (int i = 0; i < DRAW_OFFSETS_PER_PAGE; i++) {
                    data.putInt(i * drawOffsetStride, first + i);
                }
            }
            drawOffsetPages.put(first, page);
        }
        slice = page.slice((long) (baseDraw - first) * drawOffsetStride, drawOffsetStride);
        embedDrawSlices.put(baseDraw, slice);
        return slice;
    }

    public void delete() {
        material.close();
        renderOrigin.close();
        embed.close();
        embedHistory.close();
        drawOffsetPages.values().forEach(BufferRetirement::retire);
        drawOffsetPages.clear();
        embedDrawSlices.clear();
        lineFrame.close();
    }

    /**
     * One frame's time inputs; shaderpack guests evaluate time-animated instances again at the previous frame's.
     */
    private record FrameTime(float systemSeconds, float partialTick, float renderTicks, float renderSeconds,
                             int gameMillis) {
        void write(ByteBuffer buf) {
            buf.putFloat(systemSeconds);
            buf.putFloat(partialTick);
            buf.putFloat(renderTicks);
            buf.putFloat(renderSeconds);
            buf.putInt(gameMillis);
        }
    }

    private record MaterialUniform(int drawTag, int packedProperties, float glintSpeedOption,
                                   float glintStrengthOption, int itemTag, FrameTime time,
                                   FrameTime previous) implements UniformData {
        @Override
        public void write(ByteBuffer buf) {
            buf.putInt(drawTag);                    // _flw_drawPackedMaterial.x
            buf.putInt(packedProperties);           // _flw_drawPackedMaterial.y
            buf.putFloat(time.systemSeconds());     // flw_systemSeconds
            buf.putFloat(glintSpeedOption);         // flw_glintSpeedOption
            buf.putFloat(glintStrengthOption);      // flw_glintStrengthOption
            buf.putInt(itemTag);                    // _flw_drawItemTag (shaderpack guests)
            buf.putFloat(time.partialTick());       // flw_partialTick
            buf.putFloat(time.renderTicks());       // flw_renderTicks
            buf.putFloat(time.renderSeconds());     // flw_renderSeconds
            buf.putInt(time.gameMillis());          // flw_gameMillis
            previous.write(buf);                    // guest_header.vert *Prev
            buf.putInt(0);                          // std140 block padding
        }
    }

    private record RenderOriginUniform(Vec3i origin, int ambientOcclusion,
                                       int constantAmbientLight) implements UniformData {
        @Override
        public void write(ByteBuffer buf) {
            long ptr = MemoryUtil.memAddress(buf);
            MemoryUtil.memPutInt(ptr, origin.getX());
            MemoryUtil.memPutInt(ptr + 4, origin.getY());
            MemoryUtil.memPutInt(ptr + 8, origin.getZ());
            MemoryUtil.memPutInt(ptr + 12, ambientOcclusion);
            MemoryUtil.memPutInt(ptr + 16, constantAmbientLight);
            DynamicLights.write(ptr, origin);
        }
    }

    // The normal mat3 rides the upper-left of a mat4 (std140 simplicity); the shader's mat3(_flw_embedNormal)
    // extracts the 3x3. Copies guard against the environment mutating its composed matrices next frame.
    private record EmbedUniform(Matrix4f pose, Matrix4f normal, @Nullable Matrix4f previousPose)
            implements UniformData {
        @Override
        public void write(ByteBuffer buf) {
            pose.get(0, buf);    // mat4 _flw_embedPose (column-major)
            normal.get(64, buf); // mat4 _flw_embedNormal
            if (previousPose != null) {
                previousPose.get(128, buf); // mat4 _flw_embedPosePrev
            }
        }
    }

    private record LineFrameUniform() implements UniformData {
        @Override
        public void write(ByteBuffer buf) {
            buf.put(MemoryUtil.memByteBuffer(FrameUniforms.ptr(), FrameUniforms.size()));
        }
    }
}
