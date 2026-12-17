package dev.engine_room.flywheel.compat.lib;

#if MC < 26.4
import com.mojang.brigadier.arguments.DoubleArgumentType;
#endif

#if MC >= 26.4
public typealias DoubleArgument = net.minecraft.commands.arguments.DoubleArgument;
#else
public typealias DoubleArgument = DoubleArgumentType;
#endif
