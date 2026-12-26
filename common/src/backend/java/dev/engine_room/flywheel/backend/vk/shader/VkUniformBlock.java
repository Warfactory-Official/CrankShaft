package dev.engine_room.flywheel.backend.vk.shader;

import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The plain uniforms of a GL graphics stage gathered into one std140 block at a fixed set-0 binding, Vulkan GLSL
 * having no plain uniforms, with the block's host layout. Members keep source order.
 */
public final class VkUniformBlock {
    private static final Pattern PLAIN_UNIFORM = Pattern.compile(
            "(?m)^[ \\t]*uniform\\s+(bool|int|uint|float|[iu]?vec[234]|mat[34])\\s+(\\w+)\\s*;[ \\t]*$");
    private final Map<String, Integer> offsets = new HashMap<>();
    private final int size;

    private VkUniformBlock(List<String[]> members) {
        int offset = 0;
        for (String[] member : members) {
            int align = align(member[0]);
            offset = (offset + align - 1) / align * align;
            offsets.put(member[1], offset);
            offset += size(member[0]);
        }
        size = (offset + 15) / 16 * 16;
    }

    /**
     * {@code glsl} with its plain uniforms replaced by the block {@code name} at {@code binding}, and that block.
     */
    public static Folded fold(String glsl, String name, int binding) {
        Matcher matcher = PLAIN_UNIFORM.matcher(glsl);
        List<String[]> members = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        int at = -1;
        while (matcher.find()) {
            matcher.appendReplacement(out, "");
            if (at < 0) at = out.length();
            members.add(new String[]{matcher.group(1), matcher.group(2)});
        }
        matcher.appendTail(out);
        if (at >= 0) {
            StringBuilder block = new StringBuilder("layout(std140, set = 0, binding = ").append(binding)
                                                                                         .append(") uniform ")
                                                                                         .append(name).append(" {\n");
            for (String[] member : members) {
                block.append("    ").append(member[0]).append(' ').append(member[1]).append(";\n");
            }
            out.insert(at, block.append("};"));
        }
        return new Folded(out.toString(), new VkUniformBlock(members));
    }

    public int size() {
        return size;
    }

    /**
     * Whether the stage declared {@code member}.
     */
    public boolean has(String member) {
        return offsets.containsKey(member);
    }

    public void putInt(long address, String member, int value) {
        Integer offset = offsets.get(member);
        if (offset != null) MemoryUtil.memPutInt(address + offset, value);
    }

    public void putFloat(long address, String member, float value) {
        Integer offset = offsets.get(member);
        if (offset != null) MemoryUtil.memPutFloat(address + offset, value);
    }

    public void putInts(long address, String member, int x, int y, int z) {
        Integer offset = offsets.get(member);
        if (offset == null) return;
        long dst = address + offset;
        MemoryUtil.memPutInt(dst, x);
        MemoryUtil.memPutInt(dst + 4, y);
        MemoryUtil.memPutInt(dst + 8, z);
    }

    public void putInts(long address, String member, int[] values) {
        Integer offset = offsets.get(member);
        if (offset == null) return;
        for (int i = 0; i < values.length; i++) MemoryUtil.memPutInt(address + offset + i * 4L, values[i]);
    }

    public void putFloats(long address, String member, float x, float y) {
        Integer offset = offsets.get(member);
        if (offset == null) return;
        long dst = address + offset;
        MemoryUtil.memPutFloat(dst, x);
        MemoryUtil.memPutFloat(dst + 4, y);
    }

    public void putFloats(long address, String member, float x, float y, float z) {
        Integer offset = offsets.get(member);
        if (offset == null) return;
        long dst = address + offset;
        MemoryUtil.memPutFloat(dst, x);
        MemoryUtil.memPutFloat(dst + 4, y);
        MemoryUtil.memPutFloat(dst + 8, z);
    }

    public void putFloats(long address, String member, float[] values) {
        Integer offset = offsets.get(member);
        if (offset == null) return;
        for (int i = 0; i < values.length; i++) MemoryUtil.memPutFloat(address + offset + i * 4L, values[i]);
    }

    public void putMat4(long address, String member, Matrix4fc value) {
        Integer offset = offsets.get(member);
        if (offset != null) value.getToAddress(address + offset);
    }

    private static int align(String type) {
        return switch (type) {
            case "bool", "int", "uint", "float" -> 4;
            case "vec2", "ivec2", "uvec2" -> 8;
            default -> 16;
        };
    }

    private static int size(String type) {
        return switch (type) {
            case "bool", "int", "uint", "float" -> 4;
            case "vec2", "ivec2", "uvec2" -> 8;
            case "vec3", "ivec3", "uvec3" -> 12;
            case "vec4", "ivec4", "uvec4" -> 16;
            case "mat3" -> 48;
            case "mat4" -> 64;
            default -> throw new IllegalArgumentException("No std140 size for " + type);
        };
    }

    public record Folded(String glsl, VkUniformBlock block) {
    }
}
