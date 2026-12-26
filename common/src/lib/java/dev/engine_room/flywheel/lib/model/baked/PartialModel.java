package dev.engine_room.flywheel.lib.model.baked;

#if FABRIC
import net.fabricmc.fabric.api.client.model.loading.v1.ExtraModelKey;
#endif
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.resources.Identifier;
#if NEOFORGE
import net.neoforged.neoforge.client.model.standalone.StandaloneModelKey;
#endif
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A handle to a JSON model not attached to any block or item; create partials at mod init, a late one stays empty until the next resource reload.
 */
public final class PartialModel {
    static final ConcurrentMap<Identifier, PartialModel> ALL = new ConcurrentHashMap<>();

    private final Identifier modelLocation;
    private final #if FABRIC ExtraModelKey #else StandaloneModelKey #endif<BlockStateModel> key;
    @Nullable
    private volatile BlockStateModel bakedModel;

    private PartialModel(Identifier modelLocation) {
        this.modelLocation = modelLocation;
        // The debug name doubles as the model id in error messages; identity, not the name, distinguishes keys.
        #if FABRIC
        this.key = ExtraModelKey.create(modelLocation::toString);
        #else
        this.key = new StandaloneModelKey<>(modelLocation::toString);
        #endif
    }

    public static PartialModel of(Identifier modelLocation) {
        return ALL.computeIfAbsent(modelLocation, PartialModel::new);
    }

    @ApiStatus.Internal
    public static Collection<PartialModel> all() {
        return ALL.values();
    }

    @Nullable
    public BlockStateModel get() {
        return bakedModel;
    }

    public Identifier modelLocation() {
        return modelLocation;
    }

    @ApiStatus.Internal
    public #if FABRIC ExtraModelKey #else StandaloneModelKey #endif<BlockStateModel> key() {
        return key;
    }

    @ApiStatus.Internal
    public void setBaked(@Nullable BlockStateModel bakedModel) {
        this.bakedModel = bakedModel;
    }
}
