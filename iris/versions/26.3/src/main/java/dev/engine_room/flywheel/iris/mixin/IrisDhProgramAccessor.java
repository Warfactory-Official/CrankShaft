package dev.engine_room.flywheel.iris.mixin;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(IrisDhProgram.class)
public interface IrisDhProgramAccessor {
    @Accessor("sources")
    Map<PatchShaderType, String> flywheel$sources();

    @Accessor("resources")
    ProgramSamplers flywheel$resources();

    @Accessor("uniforms")
    DrawUniforms flywheel$uniforms();

    @Accessor("outputs")
    ColorAttachmentPlan.Program flywheel$outputs();

    @Accessor("vertexFormat")
    VertexFormat flywheel$vertexFormat();
}
