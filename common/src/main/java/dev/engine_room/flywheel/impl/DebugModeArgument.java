package dev.engine_room.flywheel.impl;

import com.mojang.brigadier.arguments.ArgumentType;
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import net.minecraft.commands.arguments.StringRepresentableArgument;
#if MC >= 26.4
import net.minecraft.commands.arguments.SerializableArgument;
#else
import net.minecraft.commands.synchronization.SingletonArgumentInfo;
#endif

public class DebugModeArgument extends StringRepresentableArgument<DebugMode> {
    public static final DebugModeArgument INSTANCE = new DebugModeArgument();
    /** The Brigadier type command nodes take. */
    public static final ArgumentType<DebugMode> ARGUMENT =
            #if MC >= 26.4 INSTANCE.toBrigadier() #else INSTANCE #endif;
    #if MC >= 26.4
    private static final SerializableArgument.Type<DebugModeArgument> TYPE =
            SerializableArgument.singletonType(INSTANCE);
    #else
    public static final SingletonArgumentInfo<DebugModeArgument> INFO = SingletonArgumentInfo.contextFree(
            () -> INSTANCE);
    #endif

    public DebugModeArgument() {
        super(DebugMode.CODEC, DebugMode::values);
    }
    #if MC >= 26.4

    @Override
    public SerializableArgument.Type<DebugModeArgument> type() {
        return TYPE;
    }
    #endif
}
