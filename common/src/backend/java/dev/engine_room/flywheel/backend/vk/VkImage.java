package dev.engine_room.flywheel.backend.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.nio.LongBuffer;

/**
 * A raw VMA image kept in {@code VK_IMAGE_LAYOUT_GENERAL}, for storage and array access Mojang textures lack: a view
 * per level and one over every level, 2D or 2D-array over all layers. Render thread.
 */
public final class VkImage {
    private final long image;
    private final long allocation;
    private final long[] levelViews;
    private final long view;
    private final int format;
    private final int width;
    private final int height;
    private final int layers;
    private final int levels;
    private final int aspect;

    /**
     * Records the transition from undefined into {@code cmd}; contents start undefined.
     */
    public VkImage(VkCommandBuffer cmd, int format, int width, int height, int layers, int levels, int usage,
                   boolean array) {
        this.format = format;
        this.width = width;
        this.height = height;
        this.layers = layers;
        this.levels = levels;
        boolean depth = format == VK10.VK_FORMAT_D32_SFLOAT;
        aspect = depth ? VK10.VK_IMAGE_ASPECT_DEPTH_BIT : VK10.VK_IMAGE_ASPECT_COLOR_BIT;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                                                      .sType$Default()
                                                      .imageType(VK10.VK_IMAGE_TYPE_2D)
                                                      .format(format)
                                                      .mipLevels(levels)
                                                      .arrayLayers(layers)
                                                      .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                                                      .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                                                      .usage(usage)
                                                      .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                                                      .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            info.extent().set(width, height, 1);
            VmaAllocationCreateInfo allocation = VmaAllocationCreateInfo.calloc(stack)
                                                                        .usage(Vma.VMA_MEMORY_USAGE_AUTO);
            LongBuffer pImage = stack.callocLong(1);
            PointerBuffer pAllocation = stack.callocPointer(1);
            VkCaps.checkPipelineResult(Vma.vmaCreateImage(VkContext.vma(), info, allocation, pImage, pAllocation,
                    null), "far image");
            image = pImage.get(0);
            this.allocation = pAllocation.get(0);
            int viewType = array ? VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY : VK10.VK_IMAGE_VIEW_TYPE_2D;
            levelViews = new long[levels];
            for (int level = 0; level < levels; level++) levelViews[level] = view(stack, viewType, level, 1);
            view = levels == 1 ? levelViews[0] : view(stack, viewType, 0, levels);

            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack)
                                                                      .sType$Default()
                                                                      .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                                                                      .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                                                                      .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                                                      .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                                                      .image(image)
                                                                      .dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT
                                                                              | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
            barrier.subresourceRange().aspectMask(aspect).levelCount(levels).layerCount(layers);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier);
        }
    }

    public long image() {
        return image;
    }

    public int format() {
        return format;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public int layers() {
        return layers;
    }

    public int levels() {
        return levels;
    }

    public int aspect() {
        return aspect;
    }

    /**
     * Every level.
     */
    public long view() {
        return view;
    }

    public long view(int level) {
        return levelViews[level];
    }

    public void delete() {
        long image = this.image;
        long allocation = this.allocation;
        long view = this.view;
        long[] levelViews = this.levelViews;
        VkContext.deferDestroy(() -> {
            if (levelViews.length > 1) VK10.vkDestroyImageView(VkContext.vkDevice(), view, null);
            for (long levelView : levelViews) VK10.vkDestroyImageView(VkContext.vkDevice(), levelView, null);
            Vma.vmaDestroyImage(VkContext.vma(), image, allocation);
        });
    }

    private long view(MemoryStack stack, int viewType, int baseLevel, int levelCount) {
        VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                                                          .sType$Default()
                                                          .image(image)
                                                          .viewType(viewType)
                                                          .format(format);
        info.subresourceRange().aspectMask(aspect).baseMipLevel(baseLevel).levelCount(levelCount)
            .baseArrayLayer(0).layerCount(layers);
        LongBuffer pView = stack.callocLong(1);
        VkCaps.checkPipelineResult(VK10.vkCreateImageView(VkContext.vkDevice(), info, null, pView), "far image view");
        return pView.get(0);
    }
}
