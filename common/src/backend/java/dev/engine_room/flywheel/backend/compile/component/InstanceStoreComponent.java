package dev.engine_room.flywheel.backend.compile.component;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.layout.Layout;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.glsl.generate.FnSignature;
import dev.engine_room.flywheel.backend.glsl.generate.GlslBuilder;
import dev.engine_room.flywheel.lib.util.ResourceUtil;

import java.util.Collection;
import java.util.List;

/**
 * An instance type's GLSL struct under an author's name and the store into an
 * {@link dev.engine_room.flywheel.api.compute.InstanceBlock}'s slot. The block's header in the heap: capacity, instance
 * stride, then per page of 32 slots the first uint of its instances, its page descriptor, its visibility word and last
 * frame's.
 */
public final class InstanceStoreComponent implements SourceComponent {
    private final String structName;
    private final Layout layout;
    private final List<SourceComponent> included;

    /**
     * The caller declares the writable heap and {@code _flw_objects} before it.
     */
    public InstanceStoreComponent(String name, InstanceType<?> type) {
        structName = name;
        layout = type.layout();
        included = List.of(new InstanceStructComponent(layout, name));
    }

    @Override
    public String name() {
        return ResourceUtil.rl("instance_store").toString() + "/" + structName;
    }

    @Override
    public Collection<? extends SourceComponent> included() {
        return included;
    }

    @Override
    public String source() {
        var builder = new GlslBuilder();
        builder.function()
               .signature(FnSignature.create()
                                     .returnType("void")
                                     .name(structName + "_store")
                                     .arg("uint", "block")
                                     .arg("uint", "slot")
                                     .arg(structName, "value")
                                     .build())
               .body(body -> {
                   body.raw("uint pages = (flw_heap[block] + 31u) >> 5u;");
                   body.raw("uint page = block + 2u + (slot >> 5u);");
                   body.raw("uint base = flw_heap[page] + (slot & 31u) * flw_heap[block + 1u];");
                   body.raw(LayoutPacker.store(layout, "value", "_flw_objects", "base").prettyPrint());
                   body.raw("atomicOr(flw_heap[page + 2u * pages], 1u << (slot & 31u));");
               });
        builder.blankLine();
        return builder.build();
    }
}
