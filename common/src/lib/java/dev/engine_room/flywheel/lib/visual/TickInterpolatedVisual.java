package dev.engine_room.flywheel.lib.visual;

/**
 * A visual whose pose can start changing only on a client tick. The manager checks it at registration
 * and after each tick, before frame workers run. Return true for the entire interpolation interval
 * and until the rendered pose has caught up, including after a period outside the view.
 */
public interface TickInterpolatedVisual extends SimpleDynamicVisual {
    boolean needsFrame();
}
