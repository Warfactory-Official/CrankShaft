package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
#if MC >= 26.4
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.core.Holder;
#endif
import dev.engine_room.flywheel.impl.compat.EntityFeatureCompat;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.EntityRenderers;
import net.minecraft.world.entity.EntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
#if MC < 26.4
import java.util.function.BiConsumer;
#endif

@Mixin(EntityRenderers.class)
abstract class EmfEntityRenderersMixin {
    #if MC >= 26.4
    @WrapMethod(method = "createEntityRenderers")
    private static Map<EntityType<?>, EntityRenderer<?, ?>> flywheel$publishEmfRoots(
            EntityRendererProvider.Context context, Operation<Map<EntityType<?>, EntityRenderer<?, ?>>> original,
            @Share("emfRestyled") LocalRef<Set<EntityType<?>>> restyled) {
        restyled.set(new HashSet<>());
        var renderers = original.call(context);
        EntityFeatureCompat.emfRestyled(restyled.get());
        return renderers;
    }

    // Around each type's construction, inside EMF's own per-type naming context.
    @WrapOperation(method = "createEntityRenderers", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRendererProvider;create(Lnet/minecraft/client/renderer/entity/EntityRendererProvider$Context;)Lnet/minecraft/client/renderer/entity/EntityRenderer;"))
    private static EntityRenderer<?, ?> flywheel$recordEmfRoot(EntityRendererProvider<?> provider,
                                                               EntityRendererProvider.Context context,
                                                               Operation<EntityRenderer<?, ?>> original,
                                                               @Local Holder.Reference<EntityType<?>> type,
                                                               @Share("emfRestyled") LocalRef<Set<EntityType<?>>> restyled) {
        EntityFeatureCompat.beginEmfRootCapture();
        EntityRenderer<?, ?> renderer;
        boolean baked;
        try {
            renderer = original.call(provider, context);
        } finally {
            baked = EntityFeatureCompat.endEmfRootCapture();
        }
        if (baked) restyled.get().add(type.value());
        return renderer;
    }
    #else
    // Around each type's construction, inside EMF's own per-type naming context.
    @WrapOperation(method = "createEntityRenderers", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;forEach(Ljava/util/function/BiConsumer;)V"))
    private static void flywheel$recordEmfRoots(Map<EntityType<?>, EntityRendererProvider<?>> providers,
                                                BiConsumer<EntityType<?>, EntityRendererProvider<?>> create,
                                                Operation<Void> original) {
        Set<EntityType<?>> restyled = new HashSet<>();
        original.call(providers, (BiConsumer<EntityType<?>, EntityRendererProvider<?>>) (type, provider) -> {
            EntityFeatureCompat.beginEmfRootCapture();
            boolean baked;
            try {
                create.accept(type, provider);
            } finally {
                baked = EntityFeatureCompat.endEmfRootCapture();
            }
            if (baked) restyled.add(type);
        });
        EntityFeatureCompat.emfRestyled(restyled);
    }
    #endif
}
