package dev.engine_room.flywheel.backend.compile.component;

import dev.engine_room.flywheel.api.compute.StructType;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.layout.Layout;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.glsl.generate.*;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * A {@link StructType}'s GLSL struct, stride and load, and its store when the heap is writable. One per struct and
 * program: {@link #of}.
 */
public final class StructComponent extends InstanceAssemblerComponent {
    private static final String BASE = "base";
    private final String structName;
    private final HeapComponent heap;
    private final List<SourceComponent> included;

    private StructComponent(StructType type, HeapComponent heap) {
        super(type.layout());
        structName = glslName(type.id());
        this.heap = heap;
        included = List.of(heap, new InstanceStructComponent(layout, structName));
    }

    /**
     * The accessors of {@code structs}, each once.
     */
    public static List<StructComponent> of(Collection<StructType> structs, HeapComponent heap) {
        var components = new ArrayList<StructComponent>();
        for (StructType struct : new LinkedHashSet<>(structs)) components.add(new StructComponent(struct, heap));
        return components;
    }

    /**
     * The accessors every type of a merged program reads, each once.
     */
    static List<StructComponent> ofTypes(Collection<InstanceType<?>> types, HeapComponent heap) {
        var structs = new LinkedHashSet<StructType>();
        for (InstanceType<?> type : types) structs.addAll(type.structs());
        return of(structs, heap);
    }

    /**
     * An element's stride in uints, in every buffer.
     */
    public static int uints(Layout layout) {
        return LayoutPacker.uints(layout);
    }

    private static String glslName(Identifier id) {
        return (id.getNamespace() + "_" + id.getPath()).replaceAll("[^A-Za-z0-9]", "_");
    }

    @Override
    public String name() {
        return ResourceUtil.rl("struct").toString() + "/" + structName;
    }

    @Override
    public Collection<? extends SourceComponent> included() {
        return included;
    }

    @Override
    protected void generateUnpacking(GlslBuilder builder) {
        int uints = uints(layout);
        String base = "uint " + BASE + " = address + index * " + uints + "u;";
        builder._raw("const uint " + structName + "_STRIDE = " + uints + "u;");

        var load = new GlslBlock();
        load.raw(base);
        for (int i = 0; i < uints; i++) load.raw("uint u" + i + " = flw_heap[" + BASE + " + " + i + "u];");
        load.ret(GlslExpr.call(structName, layout.elements().stream().map(this::unpackElement).toList()));
        builder.function()
               .signature(FnSignature.create()
                                     .returnType(structName)
                                     .name(structName + "_load")
                                     .arg("uint", "address")
                                     .arg("uint", "index")
                                     .build())
               .body(load);

        if (!heap.writable()) return;
        var store = new GlslBlock();
        store.raw(base);
        store.raw(LayoutPacker.store(layout, "value", "flw_heap", BASE).prettyPrint());
        builder.function()
               .signature(FnSignature.create()
                                     .returnType("void")
                                     .name(structName + "_store")
                                     .arg("uint", "address")
                                     .arg("uint", "index")
                                     .arg(structName, "value")
                                     .build())
               .body(store);
    }

    @Override
    protected GlslExpr access(int uintOffset) {
        return GlslExpr.variable("u" + uintOffset);
    }
}
