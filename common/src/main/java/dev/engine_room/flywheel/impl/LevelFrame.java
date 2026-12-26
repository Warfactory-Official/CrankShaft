package dev.engine_room.flywheel.impl;

import net.minecraft.client.renderer.SubmitNodeStorage;
import org.jspecify.annotations.Nullable;

/** Identifies the level frame and its main pass. Hand, GUI and PiP frames use separate submit storage. */
public final class LevelFrame {
    /** The task passed to FramePass.executes by LevelRenderer.addMainPass. */
    public static final String MAIN_PASS_TASK = "addMainPass -> run()V";

    @Nullable
    private static SubmitNodeStorage submits;

    private LevelFrame() {
    }

    public static void submits(SubmitNodeStorage storage) {
        submits = storage;
    }

    public static boolean owns(@Nullable SubmitNodeStorage storage) {
        return storage != null && storage == submits;
    }
}
