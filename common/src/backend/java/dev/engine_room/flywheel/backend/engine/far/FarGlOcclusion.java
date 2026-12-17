package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.backend.gl.GlTextureUnit;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import dev.engine_room.flywheel.backend.compile.AsyncGlProgram;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.FlwPrograms;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.core.ShaderCache;
import dev.engine_room.flywheel.backend.engine.indirect.DepthPyramid;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;

import java.util.List;


/**
 * The GL {@link FarOcclusion}: a merge compute into the shared {@link DepthPyramid}, then its HiZ reduction.
 */
final class FarGlOcclusion implements FarOcclusion {
    static final Identifier OPAQUE_DEPTH = ResourceUtil.rl("internal/far/opaque_depth.glsl");
    private final DepthPyramid pyramid = new DepthPyramid(IndirectPrograms.get());
    private final AsyncGlProgram mergeBuild;
    private final int sampler;
    private int width;
    private int height;

    FarGlOcclusion() {
        var compilation = new Compilation();
        compilation.version(GlslVersion.V430);
        ShaderCache.expand(List.of(FlwPrograms.SOURCES.get(OPAQUE_DEPTH)), compilation::appendComponent);
        mergeBuild = AsyncGlProgram.compute("far/opaque_depth", compilation, _ -> {
        });
        sampler = GL45C.glCreateSamplers();
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL33C.glSamplerParameteri(sampler, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
    }

    static FarComputeState borrowState() {
        return FarComputeState.captureOcclusion();
    }

    @Override
    public boolean capture(FarDepth source, Matrix4fc projection) {
        var merge = mergeBuild.get();
        if (merge == null) return false;
        width = source.width();
        height = source.height();
        pyramid.prepare(width, height);
        merge.bind();
        merge.setMat4("terrainToFar", new Matrix4f(projection).mul(new Matrix4f(source.terrainProjection()).invert()));
        merge.setMat4("vanillaToFar", new Matrix4f(projection).mul(new Matrix4f(source.vanillaProjection()).invert()));
        merge.setVec2("vanillaScale", source.vanillaUScale(), source.vanillaVScale());
        merge.setVec2("sourceSize", width, height);
        merge.setInt("terrainZeroToOne", source.terrainZeroToOne() ? 1 : 0);
        merge.setInt("vanillaZeroToOne", source.vanillaZeroToOne() ? 1 : 0);
        merge.setBool("hasVanilla", source.vanillaDepth() != null);
        merge.setFloat("terrainClear", source.terrainReverseZ() ? 0 : 1);
        merge.setFloat("vanillaClear", source.vanillaReverseZ() ? 0 : 1);
        bindTexture(11, ((GlTextureView) source.terrainDepth()).glId());
        bindTexture(12, source.vanillaDepth() == null ? 0 : ((GlTextureView) source.vanillaDepth()).glId());
        GL42C.glBindImageTexture(0, pyramid.pyramidTextureId, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT);
        GL43C.glDispatchCompute((DepthPyramid.mip0Size(width) + 7) / 8,
                (DepthPyramid.mip0Size(height) + 7) / 8, 1);
        pyramid.reduce();
        return true;
    }

    @Override
    public int levels() {
        return DepthPyramid.getImageMipLevels(DepthPyramid.mip0Size(width), DepthPyramid.mip0Size(height)) - 1;
    }

    @Override
    public int texture() {
        return pyramid.pyramidTextureId;
    }

    @Override
    public void bind(FarGpu gpu) {
        bindForCull();
    }

    /**
     * Binds the pyramid where the GL cullers, far and live-instance, sample it.
     */
    void bindForCull() {
        pyramid.bindForCull();
        GL33C.glBindSampler(10, sampler);
    }

    @Override
    public void delete() {
        pyramid.delete();
        mergeBuild.close();
        GL33C.glDeleteSamplers(sampler);
    }

    private void bindTexture(int unit, int texture) {
        if (GlTextureUnit.tracked(unit)) {
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            GlStateOps._bindTexture(texture);
        } else {
            GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        }
        GL33C.glBindSampler(unit, sampler);
    }
}
