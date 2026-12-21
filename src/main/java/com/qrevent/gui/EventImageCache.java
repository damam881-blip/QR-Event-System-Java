package com.qrevent.gui;

import javafx.scene.image.Image;

import java.io.ByteArrayInputStream;
import java.util.Base64;

/**
 * LRU cache for decoded event cover images plus the off-thread decoder.
 *
 * <p>Images arrive from {@code GET_EVENT_IMAGE} as Base64 JPEG, are decoded at
 * a bounded width ({@value #DECODE_WIDTH}px, enough for both the cards and the
 * details hero at 2x density) and cached by event id. The encoded payload is
 * size-checked before decoding, mirroring the server's 6 MiB raw limit.</p>
 */
final class EventImageCache {

    /** Matches ImageStore.MAX_RAW_BYTES (6 MiB) after Base64 encoding. */
    static final int MAX_ENCODED_CHARS = ((6 * 1024 * 1024 + 2) / 3) * 4;
    static final double DECODE_WIDTH = 800;
    static final int MAX_ENTRIES = 24;

    private final LruCache<Long, Image> images = new LruCache<>(MAX_ENTRIES);

    Image get(long eventId) {
        return images.get(eventId);
    }

    void put(long eventId, Image image) {
        if (image != null && !image.isError()) {
            images.put(eventId, image);
        }
    }

    void clear() {
        images.clear();
    }

    int size() {
        return images.size();
    }

    /** Cheap guard applied before Base64 decoding (blank, malformed size, or too large). */
    static boolean acceptable(String base64) {
        return base64 != null && !base64.isEmpty() && base64.length() <= MAX_ENCODED_CHARS
                && base64.length() % 4 == 0;
    }

    /**
     * Decodes a Base64 JPEG into a downscaled JavaFX image. Safe to call from a
     * background thread; returns {@code null} when the data is unusable so the
     * caller can show the placeholder instead.
     */
    static Image decode(String base64) {
        if (!acceptable(base64)) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(base64);
            if (raw.length < 4 || (raw[0] & 0xFF) != 0xFF || (raw[1] & 0xFF) != 0xD8) {
                return null;
            }
            Image image = new Image(new ByteArrayInputStream(raw), DECODE_WIDTH, 0, true, true);
            return image.isError() || image.getWidth() <= 0 ? null : image;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
