package dev.engine_room.flywheel.compat.lib;

#if MC < 26.4
import com.mojang.brigadier.arguments.BoolArgumentType;
#endif

#if MC >= 26.4
public typealias BooleanArgument = net.minecraft.commands.arguments.BooleanArgument;
#else
public typealias BooleanArgument = BoolArgumentType;
#endif
