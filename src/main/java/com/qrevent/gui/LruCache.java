package com.qrevent.gui;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal access-order LRU cache. Used for decoded event cover images so that
 * navigating between cards and details never downloads or decodes the same
 * image twice while memory stays bounded.
 */
final class LruCache<K, V> {

    private final int maxEntries;
    private final LinkedHashMap<K, V> map;

    LruCache(int maxEntries) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be at least 1");
        }
        this.maxEntries = maxEntries;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > LruCache.this.maxEntries;
            }
        };
    }

    V get(K key) {
        return map.get(key);
    }

    void put(K key, V value) {
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        if (value == null) {
            map.remove(key);
            return;
        }
        map.put(key, value);
    }

    void remove(K key) {
        map.remove(key);
    }

    void clear() {
        map.clear();
    }

    int size() {
        return map.size();
    }
}
