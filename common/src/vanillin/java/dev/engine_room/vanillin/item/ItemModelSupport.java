package dev.engine_room.vanillin.item;

import dev.engine_room.flywheel.lib.util.RendererReloadCache;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Support depends on the item, the stack's model override and the display context. Index by those existing
 * objects so the per-frame eligibility checks need no composite key. Both verdicts expire on renderer reload.
 */
final class ItemModelSupport {
    private static final Object NO_MODEL = new Object();
    private static final RendererReloadCache<Item, Map<Object, ItemModelSupport>> MODELS =
            new RendererReloadCache<>(_ -> new ConcurrentHashMap<>(1));

    final Map<ItemDisplayContext, Boolean> baked = new ConcurrentHashMap<>(2);
    final Map<ItemDisplayContext, Boolean> special = new ConcurrentHashMap<>(2);

    static ItemModelSupport of(ItemStack stack) {
        var model = stack.get(DataComponents.ITEM_MODEL);
        return MODELS.get(stack.getItem()).computeIfAbsent(model == null ? NO_MODEL : model,
                _ -> new ItemModelSupport());
    }
}
