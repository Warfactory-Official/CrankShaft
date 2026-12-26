package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.backend.engine.embed.Environment;
import org.jspecify.annotations.Nullable;

public abstract class AbstractInstancer<I extends Instance> implements Instancer<I> {
    public final InstanceType<I> type;
    public final Environment environment;
    public final Recreate<I> recreate;

    protected AbstractInstancer(InstancerKey<I> key, Recreate<I> recreate) {
        type = key.type();
        environment = key.environment();
        this.recreate = recreate;
        // Port: deleted handles write into the fixed-size slab trash slot, so an oversized
        // layout would be a silent native-heap overflow -- reject it up front.
        int byteSize = type.layout().byteSize();
        if (byteSize > InstanceHandleImpl.SLAB_TRASH_BYTES) {
            throw new IllegalArgumentException("Instance type layout is " + byteSize + " bytes; at most "
                    + InstanceHandleImpl.SLAB_TRASH_BYTES + " bytes are supported: " + type);
        }
    }

    public abstract InstanceHandleImpl.State<I> revealInstance(InstanceHandleImpl<I> handle, I instance, long source);

    public abstract int instanceCount();

    public abstract void parallelUpdate();

    protected final void requestCompaction() {
        recreate.drawManager().requestCompaction();
    }

    public abstract void delete();

    public abstract void clear();

    /** Origin changes run before the frame's visual workers start writing any new poses. */
    public abstract void resetMotionHistory();

    @Override
    public final void stealInstance(@Nullable I instance) {
        moveInstance(instance);
        if (instance != null) recreate.drawManager().trackFaces(instance, recreate.key());
    }

    protected abstract void moveInstance(@Nullable I instance);

    protected final void trackFaces(I instance) {
        recreate.drawManager().trackFaces(instance, recreate.key());
    }

    @Override
    public String toString() {
        return "AbstractInstancer[" + instanceCount() + ']';
    }

    public record Recreate<I extends Instance>(InstancerKey<I> key, DrawManager<?> drawManager) {
        public AbstractInstancer<I> recreate() {
            return drawManager.getInstancer(key);
        }
    }
}
