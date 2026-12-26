package dev.engine_room.flywheel.impl.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import dev.engine_room.flywheel.compat.backend.GlStateOps;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import dev.engine_room.flywheel.api.material.LightShader;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.MaterialShaders;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.*;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.far.FarGlSources;
import dev.engine_room.flywheel.backend.engine.far.FarLayerView;
import dev.engine_room.flywheel.backend.engine.far.FarStore;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitShaders;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders.Output;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.*;

import java.util.HashMap;
import java.util.Map;

/**
 * Native shading of each retained hit, before the selected shared transparency resolve: source-over layers in the
 * occluding passes, emissive ones in the emission window. Render thread.
 */
final class FarNativeLayers implements AutoCloseable {
    private final Map<MeshKey, ProgramVersions<AsyncGlProgram[]>> meshes = new HashMap<>();
    private final Map<Output, AsyncGlProgram[]> boxes = new HashMap<>();
    private @Nullable ShaderSources sources;

    boolean ready(FarStore store, @Nullable OitInsertMode mode) {
        return ready(store, mode, false);
    }

    boolean readyForBake(FarStore store, @Nullable OitInsertMode mode) {
        return ready(store, mode, true);
    }

    private boolean ready(FarStore store, @Nullable OitInsertMode mode, boolean complete) {
        if (sources != FlwPrograms.SOURCES) {
            close();
            sources = FlwPrograms.SOURCES;
        }
        var output = new Output(mode, false);
        var box = boxes.computeIfAbsent(output, this::boxPrograms);
        boolean ready = AsyncGlProgram.GROUP.state(box) == ProgramVersions.State.PUBLISHED;
        if (store.hasEmissiveLayers()) {
            var emission = boxes.computeIfAbsent(new Output(mode, true), this::boxPrograms);
            ready &= AsyncGlProgram.GROUP.state(emission) == ProgramVersions.State.PUBLISHED;
        }
        boolean meshesReady = store.prepareTranslucentMaterials(material -> {
            var versions = meshVersions(material, output);
            var programs = versions.select(ProgramGeneration.current(), key(material, output), this::meshPrograms);
            return !complete || programs != null && versions.generation().covers(ProgramGeneration.current());
        });
        return ready && meshesReady;
    }

    void draw(FarStore store, FarLayerView view, RawOitPass pass, float radius, boolean main) {
        var output = new Output(pass.insert(), pass.emission());
        int stage = output.stage(pass.wavelet());
        store.forEachTranslucentMesh(batch -> {
            if ((FarStore.layerClass(batch.material()) == FarStore.LayerClass.EMISSIVE) != pass.emission()) return;
            var versions = meshVersions(batch.material(), output);
            var programs = versions.select(ProgramGeneration.current(), key(batch.material(), output),
                    this::meshPrograms);
            if (programs == null || !versions.generation().covers(batch.required())) return;
            GlProgram program = programs[stage].get();
            pass.bind();
            program.bind();
            FarGlSources.bindTranslucentMesh(store, program, batch, view);
            bind(program, view, pass, radius, main);
            bindMaterial(program, batch.material());
            if (pass.emission()) program.setBool("_flw_farRawEmissionAlpha",
                    batch.material().transparency() != Transparency.ADDITIVE);
            if (batch.material().backfaceCulling()) GlStateOps._enableCull();
            else GlStateOps._disableCull();
            GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT,
                    batch.commandOffset(), batch.drawCount(), 48);
        });
        var builds = boxes.get(output);
        if (builds == null || AsyncGlProgram.GROUP.state(builds) != ProgramVersions.State.PUBLISHED) return;
        pass.bind();
        GlProgram program = builds[stage].get();
        program.bind();
        bind(program, view, pass, radius, main);
        FarGlSources.drawLayeredBoxes(store, program, view);
    }

    private ProgramVersions<AsyncGlProgram[]> meshVersions(Material material, Output output) {
        return meshes.computeIfAbsent(key(material, output), _ -> new ProgramVersions<>(AsyncGlProgram.GROUP));
    }

    // A material draws in the occluding passes or the emission window, never both.
    private static MeshKey key(Material material, Output output) {
        var emissive = new Output(output.insert(), FarStore.layerClass(material) == FarStore.LayerClass.EMISSIVE);
        return new MeshKey(material.light(), material.shaders(), BackendConfig.INSTANCE.lightSmoothness(), emissive);
    }

    private AsyncGlProgram[] meshPrograms(MeshKey key) {
        var programs = new AsyncGlProgram[key.output.stages()];
        for (int i = 0; i < programs.length; i++) {
            var vertex = FarLayerProducerShaders.meshVertex(key.material, RenderPassShaders.maybeBindlessGl());
            var fragment = FarLayerProducerShaders.meshFragment(key.light, key.material, key.smoothness, key.output,
                    i, RenderPassShaders.maybeBindlessGl());
            programs[i] = AsyncGlProgram.graphics("far/native_mesh/" + key.output + "/" + i,
                    vertex, fragment, FarGlSources::setupTranslucentMeshProgram);
        }
        return programs;
    }

    private AsyncGlProgram[] boxPrograms(Output output) {
        var programs = new AsyncGlProgram[output.stages()];
        for (int i = 0; i < programs.length; i++) {
            programs[i] = AsyncGlProgram.graphics("far/native_layers/" + output + "/" + i,
                    FarLayerProducerShaders.boxVertex(ShaderAssembly.NO_EXTRA),
                    FarLayerProducerShaders.boxFragment(output, i, ShaderAssembly.NO_EXTRA), _ -> {
                    });
        }
        return programs;
    }

    private static void bind(GlProgram program, FarLayerView view, RawOitPass pass, float radius, boolean main) {
        RawOitShaders.bind(program, pass.target());
        program.setVec3("_flw_farRawCamera", (float) (view.camera().x - view.renderOrigin().getX()),
                (float) (view.camera().y - view.renderOrigin().getY()),
                (float) (view.camera().z - view.renderOrigin().getZ()));
        program.setFloat("_flw_farRawRadius", radius);
        program.setBool("_flw_farRawMain", main);
        program.setSamplerBinding("_flw_farRawOpaque", 16);
        GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + 16);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, pass.opaqueDepth());
        GL33C.glBindSampler(16, ((GlSampler) RenderSystem.getSamplerCache()
                                                         .getClampToEdge(FilterMode.NEAREST)).getId());
        texture(program, "Sampler2", 2, (GlTextureView) Minecraft.getInstance().gameRenderer.lightmap(),
                (GlSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
    }

    private static void bindMaterial(GlProgram program, Material material) {
        var mc = Minecraft.getInstance();
        texture(program, "Sampler0", 0,
                (GlTextureView) mc.getTextureManager().getTexture(material.texture()).getTextureView(),
                (GlSampler) MaterialSamplers.get(material));
        texture(program, "Sampler1", 1, (GlTextureView) mc.gameRenderer.overlayTexture().getTextureView(),
                (GlSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
    }

    private static void texture(GlProgram program, String name, int unit, GlTextureView view, GlSampler sampler) {
        program.setSamplerBinding(name, unit);
        GlStateOps._activeTexture(GL13C.GL_TEXTURE0 + unit);
        GlStateOps._bindTexture(view.glId());
        GL33C.glBindSampler(unit, sampler.getId());
    }

    @Override
    public void close() {
        meshes.values().forEach(ProgramVersions::release);
        boxes.values().forEach(AsyncGlProgram.GROUP::release);
        meshes.clear();
        boxes.clear();
        sources = null;
    }

    private record MeshKey(LightShader light, MaterialShaders material, LightSmoothness smoothness, Output output) {
    }
}
