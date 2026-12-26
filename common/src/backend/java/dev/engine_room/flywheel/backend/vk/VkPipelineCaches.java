package dev.engine_room.flywheel.backend.vk;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.engine_room.flywheel.backend.FlwBackend;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;

/**
 * Device-lifetime driver pipeline cache, persisted by compatible device/cache UUID. The default Vulkan cache
 * synchronization is retained so compiler workers may use it concurrently. Save/destruction happens after joining.
 */
public final class VkPipelineCaches {
    private static long cache;
    private static Path path;
    // Set by every pipeline creation passing the cache, on any thread; save() writes only after one.
    private static volatile boolean dirty;

    private VkPipelineCaches() {
    }

    public static void initialize() {
        RenderSystem.assertOnRenderThread();
        if (cache != 0L) return;
        try (MemoryStack stack = MemoryStack.stackPush(); Arena mapping = Arena.ofConfined()) {
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(VkContext.vkDevice().getPhysicalDevice(), properties);
            byte[] uuid = new byte[VK10.VK_UUID_SIZE];
            properties.pipelineCacheUUID().get(uuid);
            path = Minecraft.getInstance().gameDirectory.toPath().resolve("cache/crankshaft/vulkan-"
                    + Integer.toUnsignedString(properties.vendorID(), 16) + "-"
                    + Integer.toUnsignedString(properties.deviceID(), 16) + "-" + HexFormat.of()
                                                                                           .formatHex(uuid) + ".bin");
            var initial = load(mapping, properties.vendorID(), properties.deviceID(), uuid);
            var info = VkPipelineCacheCreateInfo.calloc(stack).sType$Default().pInitialData(initial);
            var output = stack.callocLong(1);
            check(VK10.vkCreatePipelineCache(VkContext.vkDevice(), info, null, output), "create pipeline cache");
            cache = output.get(0);
            FlwBackend.LOGGER.info("Vulkan pipeline cache loaded {} bytes", initial == null ? 0 : initial.remaining());
        } catch (IOException e) {
            throw new UncheckedIOException("Reading Vulkan pipeline cache", e);
        }
    }

    // Vulkan consumes the bytes during creation. Closing the arena releases the file mapping
    // before the next atomic replacement, including on Windows.
    private static @Nullable ByteBuffer load(Arena mapping, int vendor, int device, byte[] uuid) throws IOException {
        if (!Files.exists(path)) return null;
        try (var input = FileChannel.open(path)) {
            long size = input.size();
            if (size == 0) return null;
            var data = input.map(FileChannel.MapMode.READ_ONLY, 0, size, mapping).asByteBuffer();
            data.order(ByteOrder.LITTLE_ENDIAN);
            if (compatible(data, vendor, device, uuid)) return data;
            FlwBackend.LOGGER.info("Discarding incompatible Vulkan pipeline cache {}", path);
            return null;
        }
    }

    private static boolean compatible(ByteBuffer header, int vendor, int device, byte[] uuid) {
        if (header.remaining() < 32) return false;
        return header.getInt(0) >= 32 && header.getInt(0) <= header.remaining()
                && header.getInt(4) == VK10.VK_PIPELINE_CACHE_HEADER_VERSION_ONE
                && header.getInt(8) == vendor && header.getInt(12) == device
                && header.slice(16, VK10.VK_UUID_SIZE).equals(ByteBuffer.wrap(uuid));
    }

    public static long handle() {
        dirty = true;
        return cache;
    }

    public static void save() {
        RenderSystem.assertOnRenderThread();
        if (cache == 0L || !dirty) return;
        dirty = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var size = stack.callocPointer(1);
            check(VK10.vkGetPipelineCacheData(VkContext.vkDevice(), cache, size, null), "query pipeline cache");
            ByteBuffer buffer = MemoryUtil.memAlloc(Math.toIntExact(size.get(0)));
            try {
                check(VK10.vkGetPipelineCacheData(VkContext.vkDevice(), cache, size, buffer), "read pipeline cache");
                buffer.limit(Math.toIntExact(size.get(0)));
                Files.createDirectories(path.getParent());
                Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
                try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    while (buffer.hasRemaining()) {
                        output.write(buffer);
                    }
                }
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                FlwBackend.LOGGER.info("Vulkan pipeline cache saved {} bytes", buffer.limit());
            } finally {
                MemoryUtil.memFree(buffer);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Saving Vulkan pipeline cache", e);
        }
    }

    public static void shutdown() {
        if (cache == 0L) return;
        save();
        VK10.vkDestroyPipelineCache(VkContext.vkDevice(), cache, null);
        cache = 0L;
    }

    private static void check(int result, String action) {
        if (result != VK10.VK_SUCCESS) throw new IllegalStateException("Vulkan error " + result + " during " + action);
    }
}
