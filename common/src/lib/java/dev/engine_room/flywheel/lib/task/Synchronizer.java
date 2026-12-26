package dev.engine_room.flywheel.lib.task;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

public final class Synchronizer implements Runnable {
    private static final AtomicIntegerFieldUpdater<Synchronizer> REMAINING =
            AtomicIntegerFieldUpdater.newUpdater(Synchronizer.class, "countDown");
    private volatile int countDown;
    private final Runnable onCompletion;

    public Synchronizer(int countDown, Runnable onCompletion) {
        this.countDown = countDown;
        this.onCompletion = onCompletion;
    }

    public void decrementAndEventuallyRun() {
        if (REMAINING.decrementAndGet(this) == 0) {
            onCompletion.run();
        }
    }

    @Override
    public void run() {
        decrementAndEventuallyRun();
    }
}
