package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.gl.GlBindlessTable;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.FunctionDefinition;
import io.github.douira.glsl_transformer.ast.node.type.specifier.FunctionPrototype;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pbr.texture.PBRTextureHolder;
import net.irisshaders.iris.pbr.texture.PBRTextureManager;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.ARBBindlessTexture;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Original albedo, normal and specular textures per retained material slot, in a storage block: GL bindless handles,
 * or on Vulkan indices into flywheel's descriptor table ({@link GuestBindless#SET}), whose companion slots hold the
 * pack's maps. Refreshed outside any pass before the frame's first static draw, so Iris can queue companion loading and
 * a newly loaded holder replaces its default next frame. Borrows texture lifetimes from Minecraft and Iris; render
 * thread only.
 */
public final class FarMaterialTextures {
    static final String BLOCK = "FarMaterialHandles";
    private static final int CHANNELS = 3;
    private static GpuTexture[] textures = new GpuTexture[0];
    private static GpuSampler[] samplers = new GpuSampler[0];
    private static long[] handles = new long[0];
    private static @Nullable GpuBuffer buffer;

    private FarMaterialTextures() {
    }

    /**
     * Whether the device can sample retained material maps; on Vulkan, a pipeline's heap must also take the table
     * ({@link GuestBindless#available}), known once its sampler discovery has finished.
     */
    static boolean available() {
        return VkContext.isVulkanHost() ? VkCaps.BINDLESS_TEXTURES_NEGOTIATED : GlCompat.SUPPORTS_BINDLESS_TEXTURES;
    }

    public static void refresh(IrisRenderingPipeline pipeline) {
        boolean vulkan = VkContext.isVulkanHost();
        int count = BindlessSlots.count();
        int length = (count + BindlessSlots.FIRST_MATERIAL_SLOT) * CHANNELS;
        int stride = vulkan ? Integer.BYTES : Long.BYTES;
        if (length > handles.length) {
            int capacity = Integer.highestOneBit(length - 1) << 1;
            textures = Arrays.copyOf(textures, capacity);
            samplers = Arrays.copyOf(samplers, capacity);
            handles = Arrays.copyOf(handles, capacity);
            if (buffer != null) Iris.getRenderBackend().retire(buffer::close);
            buffer = Iris.getRenderBackend().createStorageBuffer("flywheel far material handles",
                    (long) capacity * stride, null);
        }
        var manager = Minecraft.getInstance().getTextureManager();
        for (int i = 0; i < count; i++) {
            int slot = i + BindlessSlots.FIRST_MATERIAL_SLOT;
            var albedo = manager.getTexture(BindlessSlots.key(i).texture()).getTextureView().texture();
            var holder = PBRTextureManager.INSTANCE.getOrLoadHolder(albedo);
            int base = slot * CHANNELS;
            handles[base] = vulkan ? slot : GlBindlessTable.handle(slot);
            update(slot, base + 1, normal(holder), pipeline.normalNativeSampler());
            update(slot, base + 2, specular(holder), pipeline.specularNativeSampler());
        }
        var data = ByteBuffer.allocateDirect(length * stride).order(ByteOrder.nativeOrder());
        for (int i = 0; i < length; i++) {
            if (vulkan) data.putInt((int) handles[i]);
            else data.putLong(handles[i]);
        }
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(0, data.capacity()), data.flip());
    }

    private static GpuTextureView normal(PBRTextureHolder holder) {
        #if MC >= 26.4
        return holder.normalTexture().textureView();
        #else
        return holder.normalTexture().getTextureView();
        #endif
    }

    private static GpuTextureView specular(PBRTextureHolder holder) {
        #if MC >= 26.4
        return holder.specularTexture().textureView();
        #else
        return holder.specularTexture().getTextureView();
        #endif
    }

    // Vulkan: the companion slot of {@code slot}'s channel, written into the table each frame for its parity.
    private static void update(int slot, int index, GpuTextureView view, GpuSampler sampler) {
        if (VkContext.isVulkanHost()) {
            int channel = index - slot * CHANNELS;
            VkBindlessTable.setCompanion(slot, channel, VkContext.imageView(view), VkContext.sampler(sampler));
            textures[index] = view.texture();
            samplers[index] = sampler;
            handles[index] = VkBindlessTable.companionSlot(slot, channel);
            return;
        }
        var texture = view.texture();
        if (textures[index] == texture && samplers[index] == sampler) return;
        long handle = ARBBindlessTexture.glGetTextureSamplerHandleARB(((GlTexture) texture).glId(),
                ((GlSampler) sampler).getId());
        GlBindlessTable.makeResident(handle);
        textures[index] = texture;
        samplers[index] = sampler;
        handles[index] = handle;
    }

    /**
     * After {@link #refresh}, for a pass reading {@link #declare}'s table.
     */
    public static void buffers(Map<String, List<GpuBufferSlice>> buffers) {
        buffers.put(BLOCK, List.of(buffer.slice()));
    }

    /**
     * The expression {@code reference}, a pack sampler, takes for channel {@code channel} of the retained material
     * (0 albedo, 1 normal, 2 specular); {@code null} where Vulkan cannot take it: an argument of a pack function,
     * whose sampler parameters Iris lowers to heap indices.
     */
    static @Nullable String sampler(Root root, ReferenceExpression reference, int channel) {
        if (!VkContext.isVulkanHost()) return "_flw_farMaterialSampler(" + channel + "u)";
        var call = reference.getAncestor(FunctionCallExpression.class);
        if (call != null && call.getFunctionName() != null && root.nodeIndex.getStream(FunctionPrototype.class)
                .anyMatch(prototype -> prototype.getName().getName().equals(call.getFunctionName().getName())))
            return null;
        return "_flw_textures[nonuniformEXT(_flw_farMaterialIndices[_flw_farTextureSlot * 3u + " + channel + "u])]";
    }

    /**
     * Declares the material slot input and the table {@link #sampler}'s expressions read into {@code library}, a
     * fragment's injected declarations.
     */
    static void declare(SingleASTTransformer<JobParameters> parser, TranslationUnit tree, Compilation library) {
        library.appendComponent(new RawSource("far material slot", "flat in uint _flw_farTextureSlot;"));
        if (VkContext.isVulkanHost()) {
            // The descriptor table itself is declared after Iris's patch (GuestBindless.declareTable).
            if (!VkCaps.BINDLESS_TEXTURES_NEGOTIATED)
                throw new IllegalStateException("Retained material maps require bindless descriptor indexing");
            library.appendComponent(new RawSource("far material map indices", INDICES));
            return;
        }
        if (!GlCompat.SUPPORTS_BINDLESS_TEXTURES)
            throw new IllegalStateException("Retained material maps require GL_ARB_bindless_texture");
        GuestShaders.preamble(parser, tree, compilation -> compilation.requireExtension("GL_ARB_bindless_texture"));
        library.appendComponent(new RawSource("far material map handles", HANDLES));
    }

    /**
     * Redirects a pack fragment's reachable {@code normals}/{@code specular} samples to the retained material's maps,
     * declaring the table it reads; {@code uv}, if present, replaces their coordinate. Whether any sample was
     * redirected; on Vulkan, a sample it cannot take keeps the pack's map.
     */
    static boolean redirect(SingleASTTransformer<JobParameters> parser, TranslationUnit tree, Root root,
                            @Nullable String uv) {
        var reachable = GlslScopes.reachable(root, "main");
        var samplers = root.nodeIndex.getStream(DeclarationMember.class)
                                     .filter(member -> !member.hasAncestor(FunctionDefinition.class))
                                     .filter(member -> Set.of("normals", "specular")
                                                          .contains(member.getName().getName()))
                                     .filter(member -> ASTPrinter.printSimple(
                                             member.getAncestor(TypeAndInitDeclaration.class)
                                                   .getType().getTypeSpecifier()).strip().equals("sampler2D"))
                                     .map(member -> member.getName().getName()).collect(Collectors.toSet());
        boolean redirected = false;
        for (var reference : root.nodeIndex.getStream(ReferenceExpression.class).toList()) {
            String name = reference.getIdentifier().getName();
            if (!samplers.contains(name) || !reachable.contains(reference.getAncestor(FunctionDefinition.class))
                    || !GlslScopes.global(reference)) continue;
            String sampler = sampler(root, reference, name.equals("normals") ? 1 : 2);
            if (sampler == null) continue;
            var call = reference.getAncestor(FunctionCallExpression.class);
            if (uv != null && call != null && call.getFunctionName() != null
                    && call.getFunctionName().getName().startsWith("texture") && call.getParameters().size() >= 2) {
                call.getParameters().get(1).replaceByAndDelete(parser.parseExpression(root, uv));
                if (call.getFunctionName().getName().startsWith("textureGrad")) {
                    call.getParameters().get(2).replaceByAndDelete(parser.parseExpression(root, "dFdx(" + uv + ")"));
                    call.getParameters().get(3).replaceByAndDelete(parser.parseExpression(root, "dFdy(" + uv + ")"));
                }
            }
            reference.replaceByAndDelete(parser.parseExpression(root, sampler));
            redirected = true;
        }
        if (!redirected) return false;
        var library = new Compilation();
        library.version(ShaderAssembly.glslVersion());
        declare(parser, tree, library);
        var declarations = parser.parseTranslationUnit(root, library.assembledSource());
        tree.injectNodes(ASTInjectionPoint.BEFORE_DECLARATIONS,
                declarations.getChildren().stream().map(node -> node.cloneInto(root)).toList());
        declarations.detachAndDelete();
        return true;
    }

    private static final String HANDLES = """
            layout(std430) readonly buffer FarMaterialHandles {
                uvec2 _flw_farMaterialHandles[];
            };
            sampler2D _flw_farMaterialSampler(uint channel) {
                return sampler2D(_flw_farMaterialHandles[_flw_farTextureSlot * 3u + channel]);
            }
            """;
    private static final String INDICES = """
            layout(std430) readonly buffer FarMaterialHandles {
                uint _flw_farMaterialIndices[];
            };
            """;
}
