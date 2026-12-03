package dev.engine_room.flywheel.impl.compat;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiRenderPass;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.math.DhApiMat4f;
import org.joml.Matrix4f;

// TODO: DH API 7.3.0 setRenderDefinitionOverrideAsync + IDhApiVanillaFadeRenderer would replace only the HEAD hooks of
// the Dh*FadeMixin set once a DH release ships it; the depth-source swap stays a mixin unless the fade pass is
// reimplemented.
public final class DistantHorizonsFade {
    private static final float[] VALUES = new float[16];

    private DistantHorizonsFade() {
    }

    public static void prepare(DhApiRenderParam params) {
        Matrix4f projection = joml(params.mcProjectionMatrix);
        LodDepthPass.prepareFadeMask(params.renderPass == EDhApiRenderPass.TRANSPARENT,
                new Matrix4f(projection).mul(joml(params.mcModelViewMatrix)).invert(), projection.invert());
    }

    public static GpuTexture mask() {
        return LodDepthPass.fadeMask();
    }

    public static int maskGlId() {
        return ((GlTexture) LodDepthPass.fadeMask()).glId();
    }

    static Matrix4f joml(DhApiMat4f matrix) {
        matrix.putValuesInArray(VALUES);
        return new Matrix4f().set(VALUES).transpose();
    }
}
