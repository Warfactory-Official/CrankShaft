package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
#if MC >= 26.4
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
#endif
import dev.engine_room.flywheel.impl.compat.EntityFeatureCompat;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderers;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
#if MC < 26.4
import java.util.function.BiConsumer;
#endif

@Mixin(BlockEntityRenderers.class)
abstract class EmfBlockEntityRenderersMixin {
    // = EmfEntityRenderersMixin
    #if MC >= 26.4
    @WrapMethod(method = "createEntityRenderers")
    private static Map<BlockEntityType<?>, BlockEntityRenderer<?, ?>> flywheel$publishEmfRoots(
            BlockEntityRendererProvider.Context context,
            Operation<Map<BlockEntityType<?>, BlockEntityRenderer<?, ?>>> original,
            @Share("emfRestyled") LocalRef<Set<BlockEntityType<?>>> restyled) {
        restyled.set(new HashSet<>());
        var renderers = original.call(context);
        EntityFeatureCompat.emfRestyledBlockEntities(restyled.get());
        return renderers;
    }

    @WrapOperation(method = "createEntityRenderers", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRendererProvider;create(Lnet/minecraft/client/renderer/blockentity/BlockEntityRendererProvider$Context;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"))
    private static BlockEntityRenderer<?, ?> flywheel$recordEmfRoot(BlockEntityRendererProvider<?, ?> provider,
                                                                    BlockEntityRendererProvider.Context context,
                                                                    Operation<BlockEntityRenderer<?, ?>> original,
                                                                    @Local BlockEntityType<?> type,
                                                                    @Share("emfRestyled") LocalRef<Set<BlockEntityType<?>>> restyled) {
        EntityFeatureCompat.beginEmfRootCapture();
        BlockEntityRenderer<?, ?> renderer;
        boolean baked;
        try {
            renderer = original.call(provider, context);
        } finally {
            baked = EntityFeatureCompat.endEmfRootCapture();
        }
        if (baked) restyled.get().add(type);
        return renderer;
    }
    #else
    @WrapOperation(method = "createEntityRenderers", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;forEach(Ljava/util/function/BiConsumer;)V"))
    private static void flywheel$recordEmfRoots(Map<BlockEntityType<?>, BlockEntityRendererProvider<?, ?>> providers,
                                                BiConsumer<BlockEntityType<?>, BlockEntityRendererProvider<?, ?>> create,
                                                Operation<Void> original) {
        Set<BlockEntityType<?>> restyled = new HashSet<>();
        original.call(providers,
                (BiConsumer<BlockEntityType<?>, BlockEntityRendererProvider<?, ?>>) (type, provider) -> {
                    EntityFeatureCompat.beginEmfRootCapture();
                    boolean baked;
                    try {
                        create.accept(type, provider);
                    } finally {
                        baked = EntityFeatureCompat.endEmfRootCapture();
                    }
                    if (baked) restyled.add(type);
                });
        EntityFeatureCompat.emfRestyledBlockEntities(restyled);
    }
    #endif
}
