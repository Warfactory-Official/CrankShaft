package dev.engine_room.flywheel.backend.engine.uniform;

import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.lib.math.MoreMath;
import org.lwjgl.system.MemoryUtil;

public final class Uniforms {
    public static final int FRAME_INDEX = 8;
    public static final int OPTIONS_INDEX = 10;
    public static final int PLAYER_INDEX = 11;
    public static final int LEVEL_INDEX = 12;

    public static final String FRAME_BLOCK_NAME = "_FlwFrameUniforms";
    public static final String LINE_FRAME_BLOCK_NAME = "_FlwLineFrameUniforms";
    public static final String OPTIONS_BLOCK_NAME = "_FlwOptionsUniforms";
    public static final String PLAYER_BLOCK_NAME = "_FlwPlayerUniforms";
    public static final String LEVEL_BLOCK_NAME = "_FlwLevelUniforms";

    private static final UniformBuffer[] ALL_BUFFERS = {FrameUniforms.BUFFER, OptionsUniforms.BUFFER, PlayerUniforms.BUFFER, LevelUniforms.BUFFER};

    // The largest minUniformBufferOffsetAlignment Vulkan allows.
    private static final int VK_ALIGNMENT = 256;
    private static final int[] VK_OFFSETS = new int[ALL_BUFFERS.length];
    /**
     * Size of a Vulkan buffer holding every block, the frame's first.
     */
    public static final int VK_BYTES;

    static {
        int offset = 0;
        for (int i = 0; i < ALL_BUFFERS.length; i++) {
            VK_OFFSETS[i] = offset;
            offset = MoreMath.alignPot(offset + (int) ALL_BUFFERS[i].size(), VK_ALIGNMENT);
        }
        VK_BYTES = offset;
    }

    private Uniforms() {
    }

    /**
     * Writes every block's current contents, {@link #VK_BYTES} from {@code ptr} on.
     */
    public static void write(long ptr) {
        for (int i = 0; i < ALL_BUFFERS.length; i++) {
            MemoryUtil.memCopy(ALL_BUFFERS[i].ptr(), ptr + VK_OFFSETS[i], ALL_BUFFERS[i].size());
        }
    }

    /**
     * Whether a Vulkan compute program declares one of the blocks at {@code binding}.
     */
    public static boolean isBlock(int binding) {
        return binding >= VkShaderTransform.FRAME_UBO && binding < VkShaderTransform.FRAME_UBO + ALL_BUFFERS.length;
    }

    /**
     * The block at {@code binding} of {@code vkBuffer}, filled by {@link #write}.
     */
    public static void bind(VkDescriptorWriter writer, int binding, long vkBuffer) {
        int block = binding - VkShaderTransform.FRAME_UBO;
        writer.uniform(binding, vkBuffer, VK_OFFSETS[block], ALL_BUFFERS[block].size());
    }

    public static void bindAll(VkDescriptorWriter writer, long vkBuffer) {
        for (int i = 0; i < ALL_BUFFERS.length; i++) bind(writer, VkShaderTransform.FRAME_UBO + i, vkBuffer);
    }

    public static void update(RenderContext context) {
        FrameUniforms.update(context);
        PlayerUniforms.update(context);
        LevelUniforms.update(context);
    }

    public static void bindAll() {
        for (UniformBuffer buffer : ALL_BUFFERS) {
            buffer.bind();
        }
    }

    private static void deleteAll() {
        for (UniformBuffer buffer : ALL_BUFFERS) {
            buffer.delete();
        }
        FrameUniforms.VIEW_BUFFER.delete();
    }

    public static void setUniformBlockBindings(GlProgram program) {
        program.setUniformBlockBinding(FRAME_BLOCK_NAME, FRAME_INDEX);
        program.setUniformBlockBinding(LINE_FRAME_BLOCK_NAME, FRAME_INDEX);
        program.setUniformBlockBinding(OPTIONS_BLOCK_NAME, OPTIONS_INDEX);
        program.setUniformBlockBinding(PLAYER_BLOCK_NAME, PLAYER_INDEX);
        program.setUniformBlockBinding(LEVEL_BLOCK_NAME, LEVEL_INDEX);
    }

    public static void onReloadLevelRenderer() {
        deleteAll();
    }
}
