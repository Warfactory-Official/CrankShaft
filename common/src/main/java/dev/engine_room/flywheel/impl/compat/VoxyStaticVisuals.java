package dev.engine_room.flywheel.impl.compat;

import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.impl.far.VoxyStaticSections;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICViewport;
import me.cortex.voxy.common.world.WorldEngine;
import org.jspecify.annotations.Nullable;

/**
 * Native Voxy section submission for frozen captured meshes. All calls run on the render thread.
 */
public final class VoxyStaticVisuals {
    public static final VoxyStaticDrawProvider DRAW = new VoxyStaticDrawProvider();

    private VoxyStaticVisuals() {
    }

    public static @Nullable VoxyStaticSections current() {
        var renderer = IVoxyRenderSystemHolder.getNullable();
        return renderer == null ? null : renderer.flywheel$staticSections();
    }

    public static boolean available() {
        var sections = current();
        return sections != null && sections.available();
    }

    /**
     * Called with the host's opaque destination bound, before its following terrain stages.
     */
    public static void draw(AbstractRenderPipeline pipeline, MDICViewport viewport) {
        var sections = current();
        if (sections != null) sections.draw(pipeline, viewport);
    }

    /**
     * Native hosts, after {@link #draw}: geometry intersecting vanilla's radius, before the host's translucent terrain.
     */
    public static void drawNear(AbstractRenderPipeline pipeline, MDICViewport viewport) {
        var sections = current();
        if (sections != null) sections.drawNear(pipeline, viewport);
    }

    /**
     * Supplies geometry intersecting vanilla's radius using current main-view hardware depth.
     */
    public static void drawMain(RenderContext context) {
        var sections = current();
        if (sections != null) sections.drawMain(context);
    }

    public interface WorldAccess {
        VoxyStaticSections flywheel$staticSections();
    }

    public interface GeometryAccess {
        VoxyStaticSections flywheel$staticSections();

        void flywheel$staticSections(VoxyStaticSections sections);
    }

    public interface NodeAccess {
        void flywheel$staticSections(VoxyStaticSections sections);
    }

    public interface GenerationAccess {
        WorldEngine flywheel$world();
    }

    public interface AsyncAccess {
        VoxyStaticSections flywheel$staticSections();

        void flywheel$staticRoot(long position, boolean add);
    }
}
