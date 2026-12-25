package android.util;

import java.util.HashMap;

/** Minimal host-only stub for SACommand's GATT error table. Never packaged in the app. */
public class SparseArray<E> {
    private final HashMap<Integer, E> entries = new HashMap<>();
    public void put(int key, E value) { entries.put(key, value); }
    public E get(int key) { return entries.get(key); }
}
