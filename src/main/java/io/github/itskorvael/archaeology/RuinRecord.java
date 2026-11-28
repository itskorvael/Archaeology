package io.github.itskorvael.archaeology;

import java.util.ArrayList;
import java.util.List;

/** A placed ruin, as remembered on disk. */
final class RuinRecord {
    int id;
    String town;
    String world;
    int cx;
    int cz;
    int floorY;
    int topY;
    int surface;
    int size;
    int depth;
    long seed;
    long created;
    String admin;
    /** "placing" while blocks are going in (a crash leaves it so; undo still works), then "done". */
    String status = "placing";
    int[] min = new int[3];
    int[] max = new int[3];
    final List<int[]> suspicious = new ArrayList<>();
    int[] legendary;
    int placed;
    int skipped;
    /** The id of the main ruin this site belongs to (its own id for a main ruin, 0 in records from before sites existed). */
    int group;
    /** The shape it was laid out as, lower case (standard, well, graveyard...). Empty in older records. */
    String kind = "";
    /** The surface traces above it, one line each: "pillar x y z", "stone", "patch" or "ring". They are part of its snapshot. */
    final List<String> traces = new ArrayList<>();

    int groupId() {
        return group == 0 ? id : group;
    }

    /** An outlying site of another ruin, not a main ruin. */
    boolean isSite() {
        return group != 0 && group != id;
    }
}
