package dev.engine_room.vanillin.item;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.engine_room.flywheel.lib.util.ItemFoil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.PlayerSkinRenderCache;
import net.minecraft.client.renderer.blockentity.SkullBlockRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.special.*;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.SkullBlock;
import net.minecraft.world.level.block.entity.BannerPatternLayers;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves an item stack's special-model layers (in-hand trident/shield/skull/banner) into instanceable draw
 * plans, mirroring {@code ItemStackRenderState}'s special branch; unsupported renderers resolve to nothing.
 */
public final class SpecialItemModels {
    private SpecialItemModels() {
    }

    /**
     * {@link #resolve} yields something for this item, model and context.
     */
    public static boolean isSupported(ItemStack stack, ItemDisplayContext displayContext, @Nullable ItemOwner owner,
                                      int seed) {
        var support = ItemModelSupport.of(stack).special;
        Boolean known = support.get(displayContext);
        if (known != null) return known;
        return support.computeIfAbsent(displayContext, context -> !resolve(stack, context, owner, seed).isEmpty());
    }

    public static List<Resolved> resolve(ItemStack stack, ItemDisplayContext displayContext, @Nullable ItemOwner owner,
                                         int seed) {
        return new Resolution().resolve(stack, displayContext, owner, seed);
    }

    /**
     * One worker-side item slot. The next resolution reuses the list but never mutates a published layer or matrix.
     */
    public static final class Resolution {
        private final ItemStackRenderState renderState = new ItemStackRenderState();
        private final PoseStack.Pose pose = new PoseStack.Pose();
        private final List<Resolved> layers = new ArrayList<>(2);

        public List<Resolved> resolve(ItemStack stack, ItemDisplayContext displayContext, @Nullable ItemOwner owner,
                                      int seed) {
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.getItemModelResolver()
                     .updateForTopItem(renderState, stack, displayContext, minecraft.level, owner, seed);
            int count = 0;
            for (int i = 0; i < renderState.activeLayerCount; i++) {
                ItemStackRenderState.LayerRenderState layer = renderState.layers[i];
                if (layer.specialRenderer == null) {
                    continue;
                }
                Resolved previous = count < layers.size() ? layers.get(count) : null;
                Key key = keyFor(layer.specialRenderer, stack, previous == null ? null : previous.key());
                if (key == null) {
                    continue;
                }
                pose.setIdentity();
                layer.applyTransform(pose);
                if (previous == null) {
                    layers.add(new Resolved(key, new Matrix4f(pose.pose())));
                } else if (previous.key() != key || !previous.transform().equals(pose.pose())) {
                    layers.set(count, new Resolved(key, new Matrix4f(pose.pose())));
                }
                count++;
            }
            while (layers.size() > count) {
                layers.removeLast();
            }
            return layers;
        }
    }

    @Nullable
    private static Key keyFor(SpecialModelRenderer<?> renderer, ItemStack stack, @Nullable Key previous) {
        if (renderer instanceof TridentSpecialRenderer) {
            boolean foil = ItemFoil.of(stack);
            return previous instanceof TridentKey trident && trident.foil() == foil ? trident : new TridentKey(foil);
        }
        if (renderer instanceof ShieldSpecialRenderer shield) {
            DataComponentMap components = shield.extractArgument(stack);
            BannerPatternLayers patterns = components != null
                    ? components.getOrDefault(DataComponents.BANNER_PATTERNS, BannerPatternLayers.EMPTY)
                    : BannerPatternLayers.EMPTY;
            DyeColor baseColor = components != null ? components.get(DataComponents.BASE_COLOR) : null;
            boolean foil = ItemFoil.of(stack);
            if (previous instanceof ShieldKey key && key.baseColor() == baseColor && key.foil() == foil
                    && key.patterns().equals(patterns)) {
                return key;
            }
            return new ShieldKey(baseColor, patterns, foil);
        }
        if (renderer instanceof SkullSpecialRenderer || renderer instanceof PlayerHeadSpecialRenderer) {
            if (stack.getItem() instanceof BlockItem block && block.getBlock() instanceof AbstractSkullBlock skull) {
                return skullKey(skull.getType(), stack.get(DataComponents.PROFILE), previous);
            }
            return null;
        }
        if (renderer instanceof BannerSpecialRenderer && stack.getItem() instanceof BannerItem banner) {
            BannerPatternLayers patterns = stack.getOrDefault(DataComponents.BANNER_PATTERNS, BannerPatternLayers.EMPTY);
            if (previous instanceof BannerKey key && key.baseColor() == banner.getColor()
                    && key.patterns().equals(patterns)) {
                return key;
            }
            return new BannerKey(banner.getColor(), patterns);
        }
        return null;
    }

    @Nullable
    public static SkullKey skullKey(SkullBlock.Type type, @Nullable ResolvableProfile profile) {
        return skullKey(type, profile, null);
    }

    @Nullable
    public static SkullKey skullKey(SkullBlock.Type type, @Nullable ResolvableProfile profile, @Nullable Key previous) {
        boolean translucent = type == SkullBlock.Types.PLAYER && profile != null;
        Identifier texture = skullTexture(type, profile);
        if (previous instanceof SkullKey key && key.type() == type && key.translucentSkin() == translucent
                && key.texture().equals(texture)) {
            return key;
        }
        return texture == null ? null : new SkullKey(type, texture, translucent);
    }

    public static @Nullable Identifier skullTexture(SkullBlock.Type type, @Nullable ResolvableProfile profile) {
        if (type == SkullBlock.Types.PLAYER && profile != null) {
            PlayerSkinRenderCache.RenderInfo info = Minecraft.getInstance().playerSkinRenderCache()
                                                             .getOrDefault(profile);
            return info.playerSkin().body().texturePath();
        }
        return SkullBlockRenderer.SKIN_BY_TYPE.get(type);
    }

    public sealed interface Key permits SkullKey, TridentKey, ShieldKey, BannerKey {
    }

    public record SkullKey(SkullBlock.Type type, Identifier texture, boolean translucentSkin) implements Key {
    }

    public record TridentKey(boolean foil) implements Key {
    }

    public record ShieldKey(@Nullable DyeColor baseColor, BannerPatternLayers patterns, boolean foil) implements Key {
    }

    public record BannerKey(DyeColor baseColor, BannerPatternLayers patterns) implements Key {
    }

    public record Resolved(Key key, Matrix4f transform) {
    }

}
