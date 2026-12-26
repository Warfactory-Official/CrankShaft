package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

@Mixin({FrontendCommandEncoder.class, FrontendRenderPass.class})
abstract class AttachmentListMixin {
    // FlwImplMixinPlugin keeps each original accessor and redirects the entire projection here.
    @Unique
    private static <S, T> List<T> flywheel$mapAttachments(List<S> source, Function<S, T> accessor) {
        int size = source.size();
        if (size == 1) {
            return List.of(accessor.apply(source.getFirst()));
        }
        if (size == 2) {
            return List.of(accessor.apply(source.getFirst()), accessor.apply(source.get(1)));
        }
        var mapped = new ArrayList<T>(size);
        for (int i = 0; i < size; i++) {
            mapped.add(accessor.apply(source.get(i)));
        }
        return Collections.unmodifiableList(mapped);
    }
}
