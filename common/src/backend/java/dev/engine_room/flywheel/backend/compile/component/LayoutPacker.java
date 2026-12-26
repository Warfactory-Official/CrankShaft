package dev.engine_room.flywheel.backend.compile.component;

import dev.engine_room.flywheel.api.layout.*;
import dev.engine_room.flywheel.backend.glsl.generate.GlslBlock;
import net.minecraft.util.Mth;

import java.nio.ByteOrder;

/**
 * The inverse of {@link InstanceAssemblerComponent}'s unpacking: a struct's fields as the uints of its layout. Normalized
 * representations clamp; every conversion rounds to nearest.
 */
final class LayoutPacker {
    private static final boolean BIG_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.BIG_ENDIAN;
    private static final String COMPONENTS = "xyzw";

    private final StringBuilder[] words;

    private LayoutPacker(Layout layout, String value) {
        words = new StringBuilder[uints(layout)];
        for (Layout.Element element : layout.elements()) {
            pack(element.type(), element.byteOffset(),
                    value + "." + InstanceStructComponent.memberName(element.name()));
        }
    }

    /**
     * An element's stride in uints, in every buffer.
     */
    static int uints(Layout layout) {
        return Mth.positiveCeilDiv(layout.byteSize(), Integer.BYTES);
    }

    /**
     * Statements writing {@code value} to {@code buffer} from the uint {@code base} on.
     */
    static GlslBlock store(Layout layout, String value, String buffer, String base) {
        var body = new GlslBlock();
        StringBuilder[] words = new LayoutPacker(layout, value).words;
        for (int i = 0; i < words.length; i++) {
            body.raw(buffer + "[" + base + " + " + i + "u] = " + (words[i] == null ? "0u" : words[i]) + ";");
        }
        return body;
    }

    private void pack(ElementType type, int byteOffset, String value) {
        switch (type) {
            case ScalarElementType scalar -> packScalar(scalar.repr(), byteOffset, value);
            case VectorElementType vector -> {
                for (int i = 0; i < vector.size(); i++) {
                    packScalar(vector.repr(), byteOffset + i * vector.repr().byteSize(),
                            value + "." + COMPONENTS.charAt(i));
                }
            }
            case MatrixElementType matrix -> {
                for (int i = 0; i < matrix.rows() * matrix.columns(); i++) {
                    packScalar(matrix.repr(), byteOffset + i * matrix.repr().byteSize(),
                            value + "[" + i / matrix.rows() + "][" + i % matrix.rows() + "]");
                }
            }
            case ArrayElementType array -> {
                for (int i = 0; i < array.length(); i++) {
                    pack(array.innerType(), byteOffset + i * array.innerType().byteSize(), value + "[" + i + "]");
                }
            }
        }
    }

    private void packScalar(ValueRepr repr, int byteOffset, String value) {
        int bits = repr.byteSize() * Byte.SIZE;
        int position = byteOffset % Integer.BYTES * Byte.SIZE;
        if (BIG_ENDIAN) position = Integer.SIZE - bits - position;
        String packed = packed(repr, value);
        if (bits < Integer.SIZE) packed = "(" + packed + " & 0x" + Integer.toHexString((1 << bits) - 1) + "u)";
        if (position != 0) packed = "(" + packed + " << " + position + "u)";
        int word = byteOffset / Integer.BYTES;
        if (words[word] == null) words[word] = new StringBuilder(packed);
        else words[word].append(" | ").append(packed);
    }

    private static String packed(ValueRepr repr, String value) {
        return switch (repr) {
            case IntegerRepr _ -> "uint(" + value + ")";
            case UnsignedIntegerRepr _ -> value;
            case FloatRepr floatRepr -> switch (floatRepr) {
                case BYTE, SHORT, INT -> "uint(int(round(" + value + ")))";
                case UNSIGNED_BYTE, UNSIGNED_SHORT, UNSIGNED_INT -> "uint(round(" + value + "))";
                case NORMALIZED_BYTE -> signed(value, "127.0");
                case NORMALIZED_SHORT -> signed(value, "32767.0");
                case NORMALIZED_UNSIGNED_BYTE -> unsigned(value, "255.0");
                case NORMALIZED_UNSIGNED_SHORT -> unsigned(value, "65535.0");
                // As floats both maxima are the next power of two, which the integer conversion overflows on.
                case NORMALIZED_INT -> "(" + value + " >= 1.0 ? 0x7FFFFFFFu : uint(int(round(max(" + value
                        + ", -1.0) * 2147483648.0))))";
                case NORMALIZED_UNSIGNED_INT -> "(" + value + " >= 1.0 ? 0xFFFFFFFFu : uint(round(max(" + value
                        + ", 0.0) * 4294967296.0)))";
                case FLOAT -> "floatBitsToUint(" + value + ")";
            };
        };
    }

    private static String signed(String value, String scale) {
        return "uint(int(round(clamp(" + value + ", -1.0, 1.0) * " + scale + ")))";
    }

    private static String unsigned(String value, String scale) {
        return "uint(round(clamp(" + value + ", 0.0, 1.0) * " + scale + "))";
    }
}
