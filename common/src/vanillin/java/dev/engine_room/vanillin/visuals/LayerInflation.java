package dev.engine_room.vanillin.visuals;

import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.lib.model.part.InstanceTree;
import dev.engine_room.flywheel.lib.model.part.MeshTree;
import dev.engine_room.flywheel.lib.util.RendererReloadCache;
import dev.engine_room.flywheel.lib.vertex.DefaultVertexList;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.PartPose;
import org.joml.Matrix3f;

import java.util.ArrayList;
import java.util.List;

/**
 * Grows every part of a model layer by one distance on each face of the part's own bounds, so stacked coplanar layers
 * pass depth over the layer below without visibly resizing long parts as a uniform scale would. Each part scales per
 * axis about its bounds centre; a child undoes its parent's growth (exactly for its pivot; for its scale, projected
 * onto the child's axes).
 */
final class LayerInflation {
    private static final float[] ROOT_PARENT = {0.0F, 0.0F, 0.0F, 1.0F, 1.0F, 1.0F};
    private static final RendererReloadCache<Key, LayerInflation> CACHE = new RendererReloadCache<>(
            key -> new LayerInflation(MeshTree.of(key.layer()), key.growth()));

    // Per node in pre-order over sorted children (InstanceTree's), model px: own offset xyz, own scale xyz, parent
    // offset xyz, parent inverse scale - 1 xyz.
    private final float[][] shells;
    // Nodes with an own offset or a grown parent; the others pose without a rotation.
    private final boolean[] rotates;

    private LayerInflation(MeshTree root, float growth) {
        List<float[]> list = new ArrayList<>();
        collect(root, ROOT_PARENT, growth, list);
        shells = list.toArray(new float[0][]);
        rotates = new boolean[shells.length];
        for (int i = 0; i < shells.length; i++) {
            float[] s = shells[i];
            rotates[i] = s[0] != 0.0F || s[1] != 0.0F || s[2] != 0.0F || s[9] != 0.0F || s[10] != 0.0F
                    || s[11] != 0.0F;
        }
    }

    /**
     * The inflation adding {@code growth} model px on every face of each part of {@code layer}.
     */
    static LayerInflation of(ModelLayerLocation layer, float growth) {
        return CACHE.get(new Key(layer, growth));
    }

    private static void collect(MeshTree node, float[] parent, float growth, List<float[]> out) {
        Mesh mesh = node.mesh();
        float[] box = mesh == null ? new float[6] : box(mesh);
        var shell = new float[12];
        for (int a = 0; a < 3; a++) {
            float size = box[a + 3] - box[a];
            float scale = size == 0.0F ? 1.0F : 1.0F + 2.0F * growth / size;
            shell[a] = 0.5F * (box[a] + box[a + 3]) * (1.0F - scale);
            shell[a + 3] = scale;
            shell[a + 6] = parent[a];
            shell[a + 9] = 1.0F / parent[a + 3] - 1.0F;
        }
        out.add(shell);
        for (int i = 0; i < node.childCount(); i++) {
            collect(node.child(i), shell, growth, out);
        }
    }

    // Model px: min xyz, max xyz.
    private static float[] box(Mesh mesh) {
        float[] box = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE,
                -Float.MAX_VALUE};
        mesh.write(new DefaultVertexList() {
            @Override
            public void x(int _, float x) {
                box[0] = Math.min(box[0], x * 16.0F);
                box[3] = Math.max(box[3], x * 16.0F);
            }

            @Override
            public void y(int _, float y) {
                box[1] = Math.min(box[1], y * 16.0F);
                box[4] = Math.max(box[4], y * 16.0F);
            }

            @Override
            public void z(int _, float z) {
                box[2] = Math.min(box[2], z * 16.0F);
                box[5] = Math.max(box[5], z * 16.0F);
            }

            @Override
            public int vertexCount() {
                return mesh.vertexCount();
            }
        });
        return box;
    }

    // The parent's inverse scale along a child axis (x, y, z in the parent's frame).
    private static float shrink(float[] s, float x, float y, float z) {
        return 1.0F + x * x * s[9] + y * y * s[10] + z * z * s[11];
    }

    /**
     * Poses the {@code index}th node of the layer's tree (pre-order over sorted children) at a vanilla pose, grown.
     */
    void pose(InstanceTree node, int index, PartPose pose, Matrix3f scratch) {
        pose(node, index, pose.x(), pose.y(), pose.z(), pose.xRot(), pose.yRot(), pose.zRot(), pose.xScale(),
                pose.yScale(), pose.zScale(), scratch);
    }

    /**
     * As {@link #pose(InstanceTree, int, PartPose, Matrix3f)}, from 9 floats at {@code offset}: position, rotation,
     * scale.
     */
    void pose(InstanceTree node, int index, float[] pose, int offset, Matrix3f scratch) {
        pose(node, index, pose[offset], pose[offset + 1], pose[offset + 2], pose[offset + 3], pose[offset + 4],
                pose[offset + 5], pose[offset + 6], pose[offset + 7], pose[offset + 8], scratch);
    }

    private void pose(InstanceTree node, int index, float x, float y, float z, float xRot, float yRot, float zRot,
                      float xScale, float yScale, float zScale, Matrix3f scratch) {
        float[] s = shells[index];
        node.rotation(xRot, yRot, zRot);
        if (!rotates[index]) {
            node.pos(x, y, z);
            node.scale(xScale * s[3], yScale * s[4], zScale * s[5]);
            return;
        }
        Matrix3f r = scratch.rotationZYX(zRot, yRot, xRot);
        float ox = xScale * s[0];
        float oy = yScale * s[1];
        float oz = zScale * s[2];
        node.pos((x + r.m00() * ox + r.m10() * oy + r.m20() * oz - s[6]) * (1.0F + s[9]),
                (y + r.m01() * ox + r.m11() * oy + r.m21() * oz - s[7]) * (1.0F + s[10]),
                (z + r.m02() * ox + r.m12() * oy + r.m22() * oz - s[8]) * (1.0F + s[11]));
        node.scale(xScale * s[3] * shrink(s, r.m00(), r.m01(), r.m02()),
                yScale * s[4] * shrink(s, r.m10(), r.m11(), r.m12()),
                zScale * s[5] * shrink(s, r.m20(), r.m21(), r.m22()));
    }

    private record Key(ModelLayerLocation layer, float growth) {
    }
}
