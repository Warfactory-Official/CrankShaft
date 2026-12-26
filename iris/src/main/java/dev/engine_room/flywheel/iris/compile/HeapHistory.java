package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.compile.component.HeapComponent;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;

import java.util.BitSet;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code original} with every {@code flw_heap[i]} read through a function: the previous-frame vertex pass of shaderpack
 * motion vectors runs the same instance shaders over last frame's heap, chosen by {@code _flw_guestTime}. All roots of
 * a stage take part, or their shared includes would appear twice.
 */
record HeapHistory(SourceComponent original) implements SourceComponent {
    private static final Pattern TOKEN = Pattern.compile("//[^\\n]*|(?s:/\\*.*?\\*/)|\\bflw_heap\\s*\\[|[\\[\\]]");
    private static final String PREVIOUS = "layout(std430, binding = " + BufferBindings.HISTORY_HEAP + """
            ) restrict readonly buffer _FlwPrevHeap {
                uint _flw_prevHeap[];
            };
            uint _flw_heapWord(uint address) {
                return _flw_heapPrevious ? _flw_prevHeap[address] : flw_heap[address];
            }
            """;

    static List<SourceComponent> of(Collection<? extends SourceComponent> components) {
        return components.stream().<SourceComponent>map(HeapHistory::new).toList();
    }

    @Override
    public String name() {
        return original.name();
    }

    @Override
    public Collection<? extends SourceComponent> included() {
        return of(original.included());
    }

    @Override
    public String source() {
        return original instanceof HeapComponent ? original.source() + PREVIOUS : redirect(original.source());
    }

    private static String redirect(String source) {
        Matcher token = TOKEN.matcher(source);
        var out = new StringBuilder(source.length());
        // Which of the brackets open at the token index the heap.
        var heap = new BitSet();
        int open = 0;
        while (token.find()) {
            String text = token.group();
            if (text.startsWith("flw_heap")) {
                heap.set(open++);
                text = "_flw_heapWord(";
            } else if (text.equals("[")) {
                heap.clear(open++);
            } else if (text.equals("]") && heap.get(--open)) {
                text = ")";
            }
            token.appendReplacement(out, Matcher.quoteReplacement(text));
        }
        return token.appendTail(out).toString();
    }
}
