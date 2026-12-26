package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.RenderPassShaders;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.engine.DrawTags;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialRenderState;
import dev.engine_room.flywheel.backend.engine.MeshPool;
import dev.engine_room.flywheel.backend.engine.embed.EmbeddedEnvironment;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

public class IndirectDraw {
    private final IndirectInstancer<?> instancer;
    private final Material material;
    private final MeshPool.PooledMesh mesh;
    private final int bias;
    private final int indexOfMeshInModel;

    private final int packedFogAndCutout;
    private final int packedMaterialProperties;
    private final int packedTexIndices;
    private final ProgramGeneration required;
    private final @Nullable DrawTags tags;
    private boolean deleted;

    public IndirectDraw(IndirectInstancer<?> instancer, Material material, MeshPool.PooledMesh mesh, int bias,
                        int indexOfMeshInModel, @Nullable DrawTags tags) {
        this.instancer = instancer;
        this.material = material;
        this.mesh = mesh;
        this.bias = bias;
        this.indexOfMeshInModel = indexOfMeshInModel;
        this.tags = tags;

        mesh.acquire();

        this.packedFogAndCutout = MaterialEncoder.packUberShader(material);
        this.packedMaterialProperties = MaterialEncoder.packProperties(material);
        boolean bindless = VkContext.isVulkanHost() ? VkPrograms.bindlessTexturesEnabled()
                : GlCompat.SUPPORTS_BINDLESS_TEXTURES;
        int texSlot = bindless ? BindlessSlots.slot(material) : 0;
        int typeId = InstanceTypeIds.id(instancer.type);
        this.packedTexIndices = texSlot | (typeId << 16);
        this.required = ProgramGeneration.required(typeId, packedFogAndCutout & 0xFFFF, packedFogAndCutout >>> 16);
    }

    /**
     * {@link ShaderWarmup#skipped} for {@code draws} from {@code start} to {@code end}, exclusive.
     */
    static void skipped(List<IndirectDraw> draws, int start, int end) {
        for (int i = start; i < end; i++) {
            IndirectDraw draw = draws.get(i);
            ShaderWarmup.skipped(draw.material(), draw.instanceType());
        }
    }

    /**
     * The generation an uber program needs to draw this.
     */
    public ProgramGeneration required() {
        return required;
    }

    public boolean deleted() {
        return deleted;
    }

    public Material material() {
        return material;
    }

    public InstanceType<?> instanceType() {
        return instancer.type;
    }

    public boolean viewDepthSorted() {
        return instancer instanceof BlockInstancer<?> block && block.viewDepthSorted();
    }

    /**
     * Whether its slots, sorted by view depth, can blend in their order. Two draws of one block would each run from far
     * to near.
     */
    boolean blendsSorted() {
        return sortedOrderIndependent() && instancer.draws().size() == 1;
    }

    /**
     * Whether it occludes order-independently with slots sorted by view depth.
     */
    boolean sortedOrderIndependent() {
        return viewDepthSorted() && material.transparency() == Transparency.ORDER_INDEPENDENT;
    }

    int instanceCount() {
        return instancer.instanceCount();
    }

    /**
     * Whether one draw command can draw the instances of both.
     */
    boolean mergesWith(IndirectDraw other) {
        Material a = material, b = other.material;
        return instancer.type == other.instancer.type && mesh == other.mesh
                && instancer.environment == other.instancer.environment
                && packedFogAndCutout == other.packedFogAndCutout
                && packedMaterialProperties == other.packedMaterialProperties
                && packedTexIndices == other.packedTexIndices && MaterialRenderState.uberPipelineEquals(a, b)
                && a.texture().equals(b.texture()) && a.blur() == b.blur() && a.mipmap() == b.mipmap()
                && a.useTextureSampler() == b.useTextureSampler();
    }

    public boolean isEmbedded() {
        return instancer.environment instanceof EmbeddedEnvironment;
    }

    public int drawTag() {
        return tags == null ? 0 : tags.drawTag();
    }

    public boolean embeddedVariant() {
        return isEmbedded() && RenderPassShaders.readsEmbedded(material);
    }

    public MeshPool.PooledMesh mesh() {
        return mesh;
    }

    public int bias() {
        return bias;
    }

    public int indexOfMeshInModel() {
        return indexOfMeshInModel;
    }

    public void write(long ptr) {
        write(ptr, false);
    }

    void write(long ptr, boolean direct) {
        MemoryUtil.memPutInt(ptr, mesh.indexCount()); // count
        MemoryUtil.memPutInt(ptr + 4, direct ? instancer.instanceCount() : 0); // otherwise set by the apply shader
        MemoryUtil.memPutInt(ptr + 8, mesh.firstIndex()); // firstIndex
        MemoryUtil.memPutInt(ptr + 12, mesh.baseVertex()); // baseVertex
        MemoryUtil.memPutInt(ptr + 16, instancer.baseInstance()); // baseInstance

        MemoryUtil.memPutInt(ptr + 20, instancer.modelIndex()); // modelIndex

        MemoryUtil.memPutInt(ptr + 24, instancer.environment.matrixIndex()); // matrixIndex

        MemoryUtil.memPutInt(ptr + 28, packedFogAndCutout); // packedFogAndCutout
        MemoryUtil.memPutInt(ptr + 32, packedMaterialProperties); // packedMaterialProperties
        MemoryUtil.memPutInt(ptr + 36, tags != null ? tags.itemTag() : mesh.vertexCount());
        MemoryUtil.memPutInt(ptr + 40, tags != null ? tags.drawTag() : mesh.meshletBase());
        MemoryUtil.memPutInt(ptr + 44, packedTexIndices);
    }

    public void writeWithOverrides(long ptr, int instanceIndex, Material materialOverride) {
        MemoryUtil.memPutInt(ptr, mesh.indexCount()); // count
        MemoryUtil.memPutInt(ptr + 4, 1); // instanceCount - only drawing one instance
        MemoryUtil.memPutInt(ptr + 8, mesh.firstIndex()); // firstIndex
        MemoryUtil.memPutInt(ptr + 12, mesh.baseVertex()); // baseVertex
        MemoryUtil.memPutInt(ptr + 16, instancer.local2ObjectUintOffset(
                instanceIndex));

        MemoryUtil.memPutInt(ptr + 20, instancer.modelIndex()); // modelIndex

        MemoryUtil.memPutInt(ptr + 24, instancer.environment.matrixIndex()); // matrixIndex

        MemoryUtil.memPutInt(ptr + 28, MaterialEncoder.packUberShader(materialOverride)); // packedFogAndCutout
        MemoryUtil.memPutInt(ptr + 32, MaterialEncoder.packProperties(materialOverride)); // packedMaterialProperties
        MemoryUtil.memPutInt(ptr + 36, mesh.vertexCount());
        MemoryUtil.memPutInt(ptr + 40, mesh.meshletBase());
        MemoryUtil.memPutInt(ptr + 44, packedTexIndices);
    }

    public void delete() {
        if (deleted) {
            return;
        }

        mesh.release();

        deleted = true;
    }
}
