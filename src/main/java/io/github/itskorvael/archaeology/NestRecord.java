package io.github.itskorvael.archaeology;

import java.util.ArrayList;
import java.util.List;

/** A placed nest, as remembered on disk: where its blocks are and what each one replaced. */
final class NestRecord {
    int id;
    String world;
    /** The first block, used for spacing and for listing. */
    int x;
    int y;
    int z;
    /** "sand" or "gravel": the kind of suspicious block. */
    String type = "sand";
    /** "sand" for a nest in sandy ground, "soil" for a pocket in ordinary ground. */
    String kind = "sand";
    long created;
    /** True while this nest holds a sniffer egg that nobody has found yet. */
    boolean egg;
    final List<int[]> positions = new ArrayList<>();
    /** The block data each position held before, in the same order as positions. */
    final List<String> originals = new ArrayList<>();
    /** Surface signs placed above the nest, as "x y z MATERIAL". Removed again when the nest goes. */
    final List<String> signs = new ArrayList<>();

    int chunkX() {
        return Math.floorDiv(x, 16);
    }

    int chunkZ() {
        return Math.floorDiv(z, 16);
    }
}
