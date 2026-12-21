package com.qrevent.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LruCacheTest {

    @Test
    void evictsTheLeastRecentlyUsedEntry() {
        LruCache<Long, String> cache = new LruCache<>(2);
        cache.put(1L, "one");
        cache.put(2L, "two");
        // Accessing 1 makes 2 the least recently used entry.
        assertEquals("one", cache.get(1L));
        cache.put(3L, "three");

        assertEquals(2, cache.size());
        assertEquals("one", cache.get(1L));
        assertNull(cache.get(2L));
        assertEquals("three", cache.get(3L));
    }

    @Test
    void evictsInInsertionOrderWhenNothingIsRead() {
        LruCache<Long, String> cache = new LruCache<>(2);
        cache.put(1L, "one");
        cache.put(2L, "two");
        cache.put(3L, "three");

        assertNull(cache.get(1L));
        assertEquals("two", cache.get(2L));
        assertEquals("three", cache.get(3L));
    }

    @Test
    void replacingAValueRefreshesRecencyWithoutGrowing() {
        LruCache<Long, String> cache = new LruCache<>(2);
        cache.put(1L, "one");
        cache.put(2L, "two");
        cache.put(1L, "one-updated");
        cache.put(3L, "three");

        assertEquals(2, cache.size());
        assertEquals("one-updated", cache.get(1L));
        assertNull(cache.get(2L));
        assertEquals("three", cache.get(3L));
    }

    @Test
    void nullValueRemovesTheEntryAndRemoveAndClearWork() {
        LruCache<Long, String> cache = new LruCache<>(3);
        cache.put(1L, "one");
        cache.put(2L, "two");
        cache.put(3L, "three");
        cache.put(2L, null);
        assertNull(cache.get(2L));
        assertEquals(2, cache.size());

        cache.remove(1L);
        assertNull(cache.get(1L));
        assertEquals(1, cache.size());

        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(3L));
    }

    @Test
    void staysBoundedUnderManyInserts() {
        LruCache<Long, String> cache = new LruCache<>(5);
        for (long i = 1; i <= 100; i++) {
            cache.put(i, "v" + i);
            assertEquals(Math.min(i, 5), cache.size());
        }
        assertNull(cache.get(95L));
        assertEquals("v96", cache.get(96L));
        assertEquals("v100", cache.get(100L));
    }

    @Test
    void rejectsInvalidCapacityAndNullKeys() {
        assertThrows(IllegalArgumentException.class, () -> new LruCache<String, String>(0));
        assertThrows(IllegalArgumentException.class, () -> new LruCache<String, String>(-1));
        LruCache<Long, String> cache = new LruCache<>(2);
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "x"));
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, null));
    }
}
