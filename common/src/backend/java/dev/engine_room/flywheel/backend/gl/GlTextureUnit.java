package dev.engine_room.flywheel.backend.gl;

import dev.engine_room.flywheel.compat.backend.GlStateOps;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL45C;

public enum GlTextureUnit {
    T0(0),
    T1(1),
    T2(2),
    T3(3),
    T4(4),
    T5(5),
    T6(6),
    T7(7),
    T8(8),
    T9(9),
    T10(10),
    T11(11),
    T12(12),
    T13(13),
    T14(14),
    T15(15),
    T16(16),
    T17(17),
    T18(18),
    T19(19),
    T20(20),
    T21(21),
    T22(22),
    T23(23),
    T24(24),
    T25(25),
    T26(26),
    T27(27),
    T28(28),
    T29(29),
    T30(30),
    T31(31),

    ;

    private static final GlTextureUnit[] VALUES = values();
    public final int number;
    public final int glEnum;

    GlTextureUnit(int unit) {
        this.number = unit;
        this.glEnum = GL13.GL_TEXTURE0 + unit;
    }

    /**
     * Whether Minecraft's GL state cache tracks {@code unit}'s GL_TEXTURE_2D binding, so a raw 2D bind there goes
     * through it. Engine raw bindings start at T10; the cache covers T0-T11, on 26.4 T0-T15 (frontend pipelines bind
     * up to 16 units), further under Iris. Render thread.
     */
    public static boolean tracked(int unit) {
        return unit < GlStateOps.textures().length;
    }

    /**
     * {@code glBindTextureUnit} of a 2D texture, recorded in Minecraft's GL state cache where it tracks {@code unit}.
     * Render thread.
     */
    public static void bind2D(int unit, int texture) {
        GL45C.glBindTextureUnit(unit, texture);
        if (tracked(unit)) GlStateOps.textures()[unit].binding = texture;
    }

    public static GlTextureUnit getActive() {
        return VALUES[GL13.glGetInteger(GL13.GL_ACTIVE_TEXTURE) - GL13.GL_TEXTURE0];
    }

    public static GlTextureUnit fromGlEnum(int glEnum) {
        return VALUES[glEnum - GL13.GL_TEXTURE0];
    }

    public void makeActive() {
        GlStateOps._activeTexture(glEnum);
    }
}
