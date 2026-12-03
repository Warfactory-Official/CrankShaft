package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.iris.IrisRuntime;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.irisshaders.iris.shaderpack.properties.PackRenderTargetDirectives;
import net.irisshaders.iris.shaderpack.properties.PackRenderTargetDirectives.RenderTargetSettings;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;

/**
 * Pack render-target settings under either Iris API.
 */
public final class PackTargetSettings {
    // Compat with experimental Iris: its settings map is an Int2ObjectMap.
    private static final MethodHandle SETTINGS;

    static {
        try {
            SETTINGS = MethodHandles.lookup().findVirtual(PackRenderTargetDirectives.class, "getRenderTargetSettings",
                    MethodType.methodType(IrisRuntime.EXPERIMENTAL ? Int2ObjectMap.class : Map.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private PackTargetSettings() {
    }

    @SuppressWarnings("unchecked")
    public static Map<Integer, RenderTargetSettings> of(PackRenderTargetDirectives directives) {
        try {
            return (Map<Integer, RenderTargetSettings>) SETTINGS.invoke(directives);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }
}
