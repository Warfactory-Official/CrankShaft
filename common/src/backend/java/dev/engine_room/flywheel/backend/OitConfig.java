package dev.engine_room.flywheel.backend;

import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.engine.indirect.GlInsertOitChain;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.StringRepresentable;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Loader persistence: register writer via {@link #setSaver}; seed startup values via {@link #loadState}.
 */
public final class OitConfig {
    public static final int MAX_LAYERS = 32;
    private static final int[] PRESET = {0, 0, 4, 8, 16};
    private static final int[] layers = new int[Path.values().length];
    private static final List<Runnable> STORAGE = new ArrayList<>();
    private static volatile Path path = Path.AUTO;
    private static ShaderpackMode shaderpackMode = ShaderpackMode.DEFERRED;
    private static BooleanSupplier shaderpackAvailable = () -> false;
    private static Runnable shaderpackReload = () -> {
    };
    #if MC < 26.3
    private static volatile boolean exactFabulous = false;
    #endif
    private static Runnable saver = () -> {
    };

    private OitConfig() {
    }

    public static void setSaver(Runnable r) {
        saver = r;
    }

    public static void loadState(Path p, int kbuffer, int mlab, int abuffer, ShaderpackMode shaderpack
                                #if MC < 26.3 , boolean exact #endif) {
        shaderpackMode = shaderpack;
        ShaderWarmup.configure(() -> {
            applyState(p, kbuffer, mlab, abuffer);
            #if MC < 26.3
            exactFabulous = exact;
            #endif
        });
    }

    private static void applyState(Path p, int kbuffer, int mlab, int abuffer) {
        select(p);
        layers[Path.KBUFFER.ordinal()] = clampLayers(kbuffer);
        layers[Path.MLAB.ordinal()] = clampLayers(mlab);
        layers[Path.ABUFFER.ordinal()] = clampLayers(abuffer);
    }

    /**
     * Iris registers active-pack detection and pipeline reload once during client backend registration.
     */
    public static void registerShaderpackOit(BooleanSupplier available, Runnable reload) {
        shaderpackAvailable = available;
        shaderpackReload = reload;
    }

    /**
     * Queried by the client settings screen; inactive or unsupported packs hide the selector.
     */
    public static boolean shaderpackOitAvailable() {
        return shaderpackAvailable.getAsBoolean();
    }

    public static ShaderpackMode shaderpackMode() {
        return shaderpackMode;
    }

    public static void setShaderpackMode(ShaderpackMode mode) {
        shaderpackMode = mode;
        saver.run();
    }

    /**
     * Sodium invokes this on the client thread after Apply has persisted the new mode.
     */
    public static void reloadShaderpackOit() {
        shaderpackReload.run();
    }

    #if MC < 26.3
    public static boolean exactFabulous() {
        return exactFabulous;
    }

    public static void setExactFabulous(boolean v) {
        exactFabulous = v;
        saver.run();
    }
    #endif

    private static int clampLayers(int v) {
        return v <= 0 ? 0 : Math.min(MAX_LAYERS, v);
    }

    public static Path path() {
        return path;
    }

    public static void setPath(Path p) {
        ShaderWarmup.configure(() -> {
            select(p);
            saver.run();
        });
    }

    private static void select(Path p) {
        // The state may load before the device that resolving asks; nothing holds storage then.
        boolean replaced = !STORAGE.isEmpty() && resolvePath(p) != resolvePath();
        path = p;
        if (replaced) STORAGE.forEach(Runnable::run);
    }

    /**
     * {@code release} frees an owner's targets and buffers of every path; it runs when another path replaces the
     * current one, and the owner's next frame allocates those it draws with. Render thread, outside any frame.
     */
    public static void registerStorage(Runnable release) {
        STORAGE.add(release);
    }

    public static void unregisterStorage(Runnable release) {
        STORAGE.remove(release);
    }

    private static boolean hostSupportsInterlock() {
        return VkContext.isVulkanHost()
                ? VkCaps.FRAGMENT_SHADER_INTERLOCK_NEGOTIATED
                : GlCompat.SUPPORTS_FRAGMENT_INTERLOCK;
    }

    public static boolean coefficientArray() {
        #if MC >= 26.4
        return false;
        #else
        return !VkContext.isVulkanHost() && GlCompat.SUPPORTS_TEXTURE_VIEW;
        #endif
    }

    private static boolean hostSupportsInsert() {
        return VkContext.isVulkanHost() ? VkCaps.FRAGMENT_STORES_AND_ATOMICS_NEGOTIATED
                : GlInsertOitChain.isSupported();
    }

    public static boolean supportsInsertMode(OitInsertMode mode) {
        if (!hostSupportsInsert() || !ProgramAvailability.allows(ProgramAvailability.insert(mode))) return false;
        if (mode.needsInterlock() && !hostSupportsInterlock()) return false;
        return !VkContext.isVulkanHost() || mode != OitInsertMode.ABUFFER
                || VkCaps.MAX_PER_STAGE_DESCRIPTOR_STORAGE_BUFFERS >= 5;
    }

    public static Path resolvePath() {
        return resolvePath(path);
    }

    /**
     * Resolves a candidate without publishing it to the active renderer configuration.
     */
    public static Path resolvePath(Path requested) {
        boolean interlock = hostSupportsInterlock();
        boolean insert = hostSupportsInsert();
        Path p = requested == Path.AUTO ? (interlock && insert ? Path.MLAB : Path.BASE) : requested;
        if (p == Path.MLAB && (!interlock || !supportsInsertMode(OitInsertMode.MLAB))
                || p == Path.KBUFFER && !supportsInsertMode(OitInsertMode.KBUFFER)
                || p == Path.ABUFFER && !supportsInsertMode(OitInsertMode.ABUFFER)
                || p != Path.BASE && !insert) {
            p = Path.BASE;
        }
        return p;
    }

    public static @Nullable OitInsertMode resolveInsertMode() {
        return switch (resolvePath()) {
            case KBUFFER -> OitInsertMode.KBUFFER;
            case MLAB -> OitInsertMode.MLAB;
            case ABUFFER -> OitInsertMode.ABUFFER;
            case AUTO, #if MC >= 26.4 DEPTH_BIN #else WAVELET #endif -> null;
        };
    }

    private static Path pathOf(OitInsertMode mode) {
        return switch (mode) {
            case KBUFFER -> Path.KBUFFER;
            case MLAB -> Path.MLAB;
            case ABUFFER -> Path.ABUFFER;
        };
    }

    public static int layersFor(OitInsertMode mode) {
        Path p = pathOf(mode);
        int v = layers[p.ordinal()];
        return v == 0 ? PRESET[p.ordinal()] : v;
    }

    public static void setLayers(Path p, int v) {
        layers[p.ordinal()] = clampLayers(v);
        saver.run();
    }

    public static int rawLayers(Path p) {
        return layers[p.ordinal()];
    }

    public static int preset(Path p) {
        return PRESET[p.ordinal()];
    }

    public static void resetLayers() {
        Arrays.fill(layers, 0);
        saver.run();
    }

    public static @Nullable OitInsertMode setLayersForEffective(int n) {
        OitInsertMode m = resolveInsertMode();
        if (m != null) {
            setLayers(pathOf(m), n);
        }
        return m;
    }

    /**
     * Client-thread command feedback; {@link #status()} retains the diagnostic log format.
     */
    public static MutableComponent statusComponent() {
        var result = Component.translatable("command.flywheel.oit.status", path.getSerializedName());
        Path resolved = resolvePath();
        if (resolved != path)
            result.append(Component.translatable("command.flywheel.oit.resolved", resolved.getSerializedName()));
        var budgets = Component.empty();
        for (OitInsertMode mode : OitInsertMode.VALUES) {
            if (!budgets.getSiblings().isEmpty()) budgets.append(", ");
            budgets.append(Component.translatable("command.flywheel.oit.layer_budget",
                    mode.name().toLowerCase(Locale.ROOT), layersFor(mode)));
            if (layers[pathOf(mode).ordinal()] == 0)
                budgets.append(Component.translatable("command.flywheel.oit.preset"));
        }
        result.append(Component.translatable("command.flywheel.oit.layers", budgets));
        #if MC < 26.3
        result.append(Component.translatable("command.flywheel.oit.weather", Component.translatable(exactFabulous
                ? "command.flywheel.oit.weather.exact" : "command.flywheel.oit.weather.layered")));
        #endif
        return result;
    }

    public static String status() {
        StringBuilder sb = new StringBuilder("OIT: path=").append(path.getSerializedName());
        Path resolved = resolvePath();
        if (resolved != path) {
            sb.append(" (-> ").append(resolved.getSerializedName()).append(')');
        }
        sb.append(" | layers:");
        for (OitInsertMode m : OitInsertMode.VALUES) {
            int raw = layers[pathOf(m).ordinal()];
            sb.append(' ').append(m.name().toLowerCase(Locale.ROOT)).append('=').append(layersFor(m));
            if (raw == 0) {
                sb.append("(preset)");
            }
        }
        #if MC < 26.3
        sb.append(" | weather=").append(exactFabulous ? "exact" : "layered");
        #endif
        return sb.toString();
    }

    public enum ShaderpackMode implements StringRepresentable {
        FORWARD, DEFERRED;

        @Override
        public String getSerializedName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Path implements StringRepresentable {
        // 26.4: vanilla's depth bins replace the wavelet chain.
        AUTO, #if MC >= 26.4 DEPTH_BIN, #else WAVELET, #endif KBUFFER, MLAB, ABUFFER;

        /** The path every host supports; insert paths resolve to it when unsupported. */
        public static final Path BASE = #if MC >= 26.4 DEPTH_BIN #else WAVELET #endif;

        @Override
        public String getSerializedName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
