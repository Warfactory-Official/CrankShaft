package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.vk.VkContext;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Reconstructs a bounded source/pixel window of published layered records without shading or flattening it, into
 * a hit buffer of {@link FarLayerPixels#RECORD}s that pack hosts read. The caller submits every window, bounds its
 * maximum hit count before drawing, and restores borrowed host state around the complete sequence. Render thread.
 */
public abstract class FarLayerCapture implements AutoCloseable {
    /**
     * The hit buffer capture stages append to.
     */
    public static final String RECORDS = FarLayerPixels.RECORD + """
            layout(std430, binding=13) buffer _FlwFarHits {
                uvec4 _flw_farHitHeader;
                _FlwFarHit _flw_farHits[];
            };
            """;
    // A record's FarStore.LayerClass bit from its authored flags.
    static final String CLASS = """
            uint _flw_farLayerClass(uint flags) {
                return (flags & %du) != 0u ? %du : %du;
            }
            """.formatted(FarStore.LAYER_EMISSIVE, FarStore.LayerClass.EMISSIVE.bit(),
            FarStore.LayerClass.SOURCE_OVER.bit());
    /**
     * The box capture's fragment stage after {@code internal/far/layer_sample.glsl}.
     */
    public static final String WRITER = RECORDS + CLASS + """
            flat in uint _flw_farLayerPartSlot;
            in vec3 _flw_farLayerWorld;
            uniform uint _flw_farIrisClasses;
            uniform uint _flw_farIrisFirstSurface;
            uniform uint _flw_farIrisSurfaceCount;
            uniform uint _flw_farIrisWidth;
            uniform vec2 _flw_farIrisSize;
            uniform mat4 _flw_farIrisInverseViewProjection;
            uniform bool _flw_farIrisReverseZ;
            void main() {
                vec2 uv = gl_FragCoord.xy / _flw_farIrisSize;
                bool perspective = any(notEqual(vec3(_flw_farLayerViewProjection[0][3],
                        _flw_farLayerViewProjection[1][3], _flw_farLayerViewProjection[2][3]), vec3(0.0)));
                vec3 origin = _flw_farLayerCamera;
                vec3 direction = _flw_farLayerWorld - origin;
                if (!perspective) {
                    float lowDepth = _flw_farLayerZeroToOne ? 0.0 : -1.0;
                    vec4 nearPoint = _flw_farIrisInverseViewProjection * vec4(uv * 2.0 - 1.0,
                            _flw_farIrisReverseZ ? 1.0 : lowDepth, 1.0);
                    vec4 farPoint = _flw_farIrisInverseViewProjection * vec4(uv * 2.0 - 1.0,
                            _flw_farIrisReverseZ ? lowDepth : 1.0, 1.0);
                    origin = nearPoint.xyz / nearPoint.w;
                    direction = farPoint.xyz / farPoint.w - origin;
                }
                FarLayerRay ray = _flw_farBeginRay(_flw_farLayerPartSlot, origin, direction,
                        _flw_farIrisFirstSurface, _flw_farIrisSurfaceCount);
                FarLayerHit hit;
                while (_flw_farNextHit(ray, hit)) {
                    if ((_flw_farLayerClass(hit.identity.z) & _flw_farIrisClasses) == 0u) continue;
                    uint index = atomicAdd(_flw_farHitHeader.x, 1u);
                    vec3 world = hit.positionDepth.xyz - _flw_farLayerCamera;
                    uint pixel = uint(gl_FragCoord.x) + uint(gl_FragCoord.y) * _flw_farIrisWidth;
                    _flw_farHits[index] = _FlwFarHit(hit.albedo, hit.normalDiffuse, hit.lightCoverage, hit.material,
                            vec4(world, hit.positionDepth.w), uvec4(hit.identity.xyz, pixel), hit.tangent,
                            hit.uvJacobian);
                }
            }
            """;

    /**
     * The service of the current device.
     */
    public static FarLayerCapture create() {
        return VkContext.isVulkanHost() ? new VkFarLayerCapture() : new GlFarLayerCapture();
    }

    public abstract boolean ready();

    /**
     * After readiness, captures one complete window of the published brick in {@code partSlot}. maximumHits bounds
     * pixel coverage times source count; it is an allocation bound, never a truncation policy.
     * {@code classes}: the {@link FarStore.LayerClass#bit()}s of the records kept. The hits stay valid until the
     * next window is captured.
     */
    abstract GpuBuffer capture(FarStore store, FarLayerView view, int partSlot, int x, int y, int width, int height,
                               int firstSurface, int surfaceCount, int maximumHits, int classes);

    /**
     * The device state a window sequence borrows from {@code store}'s device and its host.
     */
    abstract FarGpu.Scope scope(FarStore store);

    /**
     * Records one window holds within the device's storage limit.
     */
    static int maximumRecords(FarStore store) {
        return (int) ((Math.min(16L * 1024 * 1024, store.gpu().maxStorageBlock()) - FarLayerPixels.HEADER_BYTES)
                / FarLayerPixels.HIT_BYTES);
    }

    /**
     * After producer and shading readiness, uses the store's animated conservative rectangles for every part.
     */
    public void draw(FarStore store, FarLayerView view, int classes, Consumer<Window> shade) {
        draw(store, view, part -> new PixelBounds(part.x(), part.y(), part.width(), part.height()), classes, shade);
    }

    /**
     * After producer and shading readiness, visits every published part with a record of {@code classes} and every
     * source/pixel window. bounds supplies projected conservative coverage, avoiding full-viewport traversal for a
     * small distant box.
     */
    public void draw(FarStore store, FarLayerView view, Function<FarStore.LayerPart, PixelBounds> bounds,
                     int classes, Consumer<Window> shade) {
        try (var _ = scope(store)) {
            drawWindows(store, view, bounds, classes, shade);
        }
    }

    private void drawWindows(FarStore store, FarLayerView view, Function<FarStore.LayerPart, PixelBounds> bounds,
                             int classes, Consumer<Window> shade) {
        int maximumRecords = maximumRecords(store);
        store.forEachLayeredPart(view, part -> {
            if ((part.classes() & classes) == 0) return;
            var rectangle = bounds.apply(part);
            if (rectangle.width() == 0 || rectangle.height() == 0 || part.surfaceCount() == 0) return;
            long area = (long) rectangle.width() * rectangle.height();
            int sourceWindow = Math.min(part.surfaceCount(),
                    Math.max(1, maximumRecords / (int) Math.min(area, maximumRecords)));
            int pixelWindow = maximumRecords / sourceWindow;
            int windowWidth = Math.min(rectangle.width(), pixelWindow);
            int windowHeight = Math.min(rectangle.height(), pixelWindow / windowWidth);
            for (int first = 1; first <= part.surfaceCount(); first += sourceWindow) {
                int sourceCount = Math.min(sourceWindow, part.surfaceCount() - first + 1);
                for (int y = rectangle.y(); y < rectangle.y() + rectangle.height(); y += windowHeight) {
                    int height = Math.min(windowHeight, rectangle.y() + rectangle.height() - y);
                    for (int x = rectangle.x(); x < rectangle.x() + rectangle.width(); x += windowWidth) {
                        int width = Math.min(windowWidth, rectangle.x() + rectangle.width() - x);
                        int maximumHits = width * height * sourceCount;
                        var buffer = capture(store, view, part.partSlot(), x, y, width, height, first,
                                sourceCount, maximumHits, classes);
                        shade.accept(new Window(buffer, maximumHits, view));
                    }
                }
            }
        });
    }

    @Override
    public abstract void close();

    /**
     * Half-open, viewport-clipped conservative coverage for one box. Empty rectangles submit no records.
     */
    public record PixelBounds(int x, int y, int width, int height) {
    }

    /**
     * Borrowed until the next window is captured; the consumer shades it synchronously on the render thread.
     */
    public record Window(GpuBuffer hits, int maximumHits, FarLayerView view) {
    }
}
