package dev.engine_room.flywheel.backend.engine.terrain;

import dev.engine_room.flywheel.lib.util.TerrainReceivers;
import net.minecraft.client.multiplayer.ClientLevel;
#if MC >= 26.4
import com.mojang.blaze3d.vertex.SectionBufferBuilder;
#endif
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Receiver matching in a meshing worker's section coordinates, before any GPU geometry upload.
 */
public final class TerrainReceiverCompilation {
    public static final int[] EMPTY = new int[0];
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private TerrainReceiverCompilation() {
    }

    public static @Nullable Context begin(ClientLevel level, long section) {
        var previous = CURRENT.get();
        var faces = TerrainReceivers.snapshot(level).section(section);
        if (faces.isEmpty() && previous == null) return null;
        var context = new Context(previous, faces);
        CURRENT.set(context);
        return context;
    }

    public static @Nullable Context current() {
        return TerrainReceivers.active() ? CURRENT.get() : null;
    }

    public static final class Context implements AutoCloseable {
        private final @Nullable Context previous;
        private final TerrainReceivers.Section faces;
        private final float[] quad = new float[20];
        private final int[] scratch = new int[12];

        private Context(@Nullable Context previous, TerrainReceivers.Section faces) {
            this.previous = previous;
            this.faces = faces;
        }

        public float[] quad() {
            return quad;
        }

        public int match() {
            return faces.find(quad, scratch);
        }

        public int[] capture(ByteBuffer vertices, int stride, int positionOffset, int uvOffset) {
            if (faces.isEmpty()) return EMPTY;
            var source = vertices.duplicate().order(ByteOrder.nativeOrder());
            int count = source.remaining() / stride;
            int[] result = EMPTY;
            for (int first = 0; first < count; first += 4) {
                for (int vertex = 0; vertex < 4; vertex++) {
                    int offset = source.position() + (first + vertex) * stride, target = vertex * 5;
                    quad[target] = source.getFloat(offset + positionOffset);
                    quad[target + 1] = source.getFloat(offset + positionOffset + 4);
                    quad[target + 2] = source.getFloat(offset + positionOffset + 8);
                    quad[target + 3] = source.getFloat(offset + uvOffset);
                    quad[target + 4] = source.getFloat(offset + uvOffset + 4);
                }
                int id = match();
                if (id == 0) continue;
                if (result.length == 0) result = new int[count];
                Arrays.fill(result, first, first + 4, id);
            }
            return result;
        }

        #if MC >= 26.4
        /**
         * Vertex-pulled section geometry ({@link SectionBufferBuilder}): {@code quads} faces of {@code faceSize} bytes,
         * then the baked quads they index, four corners of {@code bakedFaceSize / 4} bytes each. One id per
         * {@code texelSize} bytes, set on each face's first texel; positions are the sums the terrain shader emits.
         */
        public int[] captureFaces(ByteBuffer vertices, int quads, int faceSize, int bakedFaceSize, int texelSize) {
            if (faces.isEmpty()) return EMPTY;
            var source = vertices.duplicate().order(ByteOrder.nativeOrder());
            int start = source.position(), baked = start + quads * faceSize, corner = bakedFaceSize / 4;
            int[] result = EMPTY;
            for (int face = 0; face < quads; face++) {
                int offset = start + face * faceSize, packed = source.getInt(offset);
                // SectionBufferBuilder.addQuad: packed position at 0, baked quad index at 20.
                int bakedQuad = baked + source.getInt(offset + 20) * bakedFaceSize;
                float x = SectionBufferBuilder.unpackPositionChannel(packed);
                float y = SectionBufferBuilder.unpackPositionChannel(packed >> 8);
                float z = SectionBufferBuilder.unpackPositionChannel(packed >> 16);
                for (int vertex = 0; vertex < 4; vertex++) {
                    // SectionBufferBuilder.writeBakedQuad: xyz floats, then the UVPair-packed u (low) and v (high).
                    int at = bakedQuad + vertex * corner, target = vertex * 5;
                    quad[target] = x + source.getFloat(at);
                    quad[target + 1] = y + source.getFloat(at + 4);
                    quad[target + 2] = z + source.getFloat(at + 8);
                    quad[target + 3] = source.getFloat(at + 12);
                    quad[target + 4] = source.getFloat(at + 16);
                }
                int id = match();
                if (id == 0) continue;
                if (result.length == 0) result = new int[source.remaining() / texelSize];
                result[face * faceSize / texelSize] = id;
            }
            return result;
        }
        #endif

        @Override
        public void close() {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }
}
