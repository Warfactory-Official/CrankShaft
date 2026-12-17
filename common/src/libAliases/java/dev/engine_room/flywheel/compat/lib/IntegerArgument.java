package dev.engine_room.flywheel.compat.lib;

#if MC < 26.4
import com.mojang.brigadier.arguments.IntegerArgumentType;
#endif

#if MC >= 26.4
public typealias IntegerArgument = net.minecraft.commands.arguments.IntegerArgument;
#else
public typealias IntegerArgument = IntegerArgumentType;
#endif
