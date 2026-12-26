package dev.engine_room.flywheel.impl;

import org.joml.Quaternionf;

/** Temporary rotation owned by a quad particle group's render state, valid for one extraction. */
public interface ParticleRotation {
    Quaternionf flywheel$resetRotation();
}
