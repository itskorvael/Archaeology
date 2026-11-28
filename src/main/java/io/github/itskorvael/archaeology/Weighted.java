package io.github.itskorvael.archaeology;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** A list of things with weights, from which one can be picked at random. */
final class Weighted<T> {
    private final List<T> items = new ArrayList<>();
    private final List<Integer> weights = new ArrayList<>();
    private int total;

    void add(T item, int weight) {
        if (weight <= 0) {
            return;
        }
        items.add(item);
        weights.add(weight);
        total += weight;
    }

    boolean isEmpty() {
        return items.isEmpty();
    }

    List<T> items() {
        return items;
    }

    T pick(Random random) {
        int n = random.nextInt(total);
        for (int i = 0; i < items.size(); i++) {
            n -= weights.get(i);
            if (n < 0) {
                return items.get(i);
            }
        }
        return items.get(items.size() - 1);
    }
}
