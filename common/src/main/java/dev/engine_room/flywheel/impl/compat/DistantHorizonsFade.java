package dev.engine_room.flywheel.impl.compat;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiRenderPass;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.math.DhApiMat4f;
import org.joml.Matrix4f;

// TODO: DH API 7.3.0 installs an IDhApiVanillaFadeRenderer only inside a whole render definition, through the single
// override slot Iris takes for shaderpacks, with no default renderers to delegate the rest to; the Dh*VanillaFade hooks
// and the depth-source swap stay until DH lets the fade or its depth source be set alone.
public final class DistantHorizonsFade {
    private static final float[] VALUES = new float[16];

    private DistantHorizonsFade() {
    }

    public static void prepare(DhApiRenderParam params) {
        Matrix4f projection = joml(params.mcProjectionMatrix);
        LodDepthPass.prepareFadeMask(params.renderPass == EDhApiRenderPass.TRANSPARENT,
                new Matrix4f(projection).mul(joml(params.mcModelViewMatrix)).invert(), projection.invert());
    }

    // DH's Blaze fade wrapped a mask in a view of its own (DistantHorizonsCompat.releaseFadeMaskView).
    private static boolean lent;

    /**
     * The mask in place of the main depth DH's Blaze fade wraps.
     */
    public static GpuTexture mask() {
        lent = true;
        return LodDepthPass.fadeMask();
    }

    static boolean lent() {
        return lent;
    }

    public static int maskGlId() {
        return ((GlTexture) LodDepthPass.fadeMask()).glId();
    }

    static Matrix4f joml(DhApiMat4f matrix) {
        matrix.putValuesInArray(VALUES);
        return new Matrix4f().set(VALUES).transpose();
    }
}
