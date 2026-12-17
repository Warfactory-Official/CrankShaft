package dev.engine_room.flywheel.impl;

import com.mojang.brigadier.arguments.ArgumentType;
import dev.engine_room.flywheel.backend.compile.LightSmoothness;
import net.minecraft.commands.arguments.StringRepresentableArgument;
#if MC >= 26.4
import net.minecraft.commands.arguments.SerializableArgument;
#else
import net.minecraft.commands.synchronization.SingletonArgumentInfo;
#endif

public class LightSmoothnessArgument extends StringRepresentableArgument<LightSmoothness> {
    public static final LightSmoothnessArgument INSTANCE = new LightSmoothnessArgument();
    /** The Brigadier type command nodes take. */
    public static final ArgumentType<LightSmoothness> ARGUMENT =
            #if MC >= 26.4 INSTANCE.toBrigadier() #else INSTANCE #endif;
    #if MC >= 26.4
    private static final SerializableArgument.Type<LightSmoothnessArgument> TYPE =
            SerializableArgument.singletonType(INSTANCE);
    #else
    public static final SingletonArgumentInfo<LightSmoothnessArgument> INFO = SingletonArgumentInfo.contextFree(
            () -> INSTANCE);
    #endif

    public LightSmoothnessArgument() {
        super(LightSmoothness.CODEC, LightSmoothness::values);
    }
    #if MC >= 26.4

    @Override
    public SerializableArgument.Type<LightSmoothnessArgument> type() {
        return TYPE;
    }
    #endif
}
