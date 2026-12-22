package cam72cam.mod.entity;

/** Selects entities for offline simulation and controls transitions based on the nearest player. */
public interface IEntityPoolPolicy {
    boolean isEnabled();

    boolean shouldPool(CustomEntity self);

    /** An offline entity can wake when the squared player distance falls below this value. */
    double getSpawnDistanceSq();

    /** A live entity can leave the world above this squared distance. Use a larger value than the wake threshold. */
    double getDespawnDistanceSq();

    /** Ticks between full proximity scans. Wake-ups may be checked more frequently. */
    int getProximityInterval();

    /** Called when the entity is spawned into the world or just loaded. */
    default void onEntitySpawned(ModdedEntity e) {}
}