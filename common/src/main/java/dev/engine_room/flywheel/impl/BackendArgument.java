package dev.engine_room.flywheel.impl;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
#if MC >= 26.4
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
#else
import net.minecraft.commands.synchronization.SingletonArgumentInfo;
#endif
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

#if MC >= 26.4
import static net.minecraft.commands.suggestions.SuggestionContext.matchesSubStr;
#else
import static net.minecraft.commands.SharedSuggestionProvider.matchesSubStr;
#endif

public class BackendArgument implements #if MC >= 26.4 SerializableArgument.ContextFree<Backend> #else ArgumentType<Backend> #endif {
    public static final BackendArgument INSTANCE = new BackendArgument();
    /** The Brigadier type command nodes take. */
    public static final ArgumentType<Backend> ARGUMENT = #if MC >= 26.4 INSTANCE.toBrigadier() #else INSTANCE #endif;
    #if MC >= 26.4
    private static final SerializableArgument.Type<BackendArgument> TYPE = SerializableArgument.singletonType(INSTANCE);
    #else
    public static final SingletonArgumentInfo<BackendArgument> INFO = SingletonArgumentInfo.contextFree(() -> INSTANCE);
    #endif
    private static final List<String> EXAMPLES = List.of("off", "flywheel:off", "instancing");
    private static final DynamicCommandExceptionType ERROR_UNKNOWN_BACKEND = new DynamicCommandExceptionType(arg -> {
        return Component.translatable("argument.flywheel_backend.id.unknown", arg);
    });

    @Override
    public Backend parse(StringReader reader) throws CommandSyntaxException {
        Identifier id = ResourceUtil.readFlywheelDefault(reader);
        Backend backend = Backend.REGISTRY.get(id);

        if (backend == null) {
            throw ERROR_UNKNOWN_BACKEND.createWithContext(reader, id.toString());
        }

        return backend;
    }

    @Override
    #if MC >= 26.4
    public CompletableFuture<Suggestions> listSuggestions(CommandContext<? extends SuggestionContext> _,
                                                         SuggestionsBuilder builder) {
    #else
    public <S> CompletableFuture<Suggestions> listSuggestions(CommandContext<S> _, SuggestionsBuilder builder) {
    #endif
        String input = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (Identifier id : Backend.REGISTRY.getAllIds()) {
            String idStr = id.toString();
            if (matchesSubStr(input, idStr) || matchesSubStr(input, id.getPath())) {
                builder.suggest(idStr);
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return EXAMPLES;
    }
    #if MC >= 26.4

    @Override
    public SerializableArgument.Type<BackendArgument> type() {
        return TYPE;
    }
    #endif
}
