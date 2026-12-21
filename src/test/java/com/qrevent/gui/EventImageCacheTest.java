package com.qrevent.gui;

import com.qrevent.registration.ImageStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure checks for the participant image cache limits and guarded Base64/JPEG
 * decoding. No JavaFX toolkit is started here; malformed inputs are rejected
 * before an Image is constructed.
 */
class EventImageCacheTest {

    @Test
    void encodedLimitMatchesTheServerRawImageLimit() {
        assertEquals(ImageStore.MAX_ENCODED_LENGTH, EventImageCache.MAX_ENCODED_CHARS);
        assertEquals(((ImageStore.MAX_RAW_BYTES + 2) / 3) * 4, EventImageCache.MAX_ENCODED_CHARS);
        assertEquals(800, EventImageCache.DECODE_WIDTH);
        assertEquals(24, EventImageCache.MAX_ENTRIES);
    }

    @Test
    void acceptableRejectsMissingMalformedAndOversizedPayloads() {
        assertFalse(EventImageCache.acceptable(null));
        assertFalse(EventImageCache.acceptable(""));
        assertFalse(EventImageCache.acceptable("abc"));
        assertFalse(EventImageCache.acceptable("AAAAA"));
        assertFalse(EventImageCache.acceptable("A".repeat(EventImageCache.MAX_ENCODED_CHARS - 1)));
        assertFalse(EventImageCache.acceptable("A".repeat(EventImageCache.MAX_ENCODED_CHARS + 4)));
        assertFalse(EventImageCache.acceptable("A".repeat(EventImageCache.MAX_ENCODED_CHARS * 2)));

        assertTrue(EventImageCache.acceptable("AAAA"));
        assertTrue(EventImageCache.acceptable("A".repeat(EventImageCache.MAX_ENCODED_CHARS)));
        assertTrue(EventImageCache.acceptable("A".repeat(EventImageCache.MAX_ENCODED_CHARS - 4)));
    }

    @Test
    void decodeReturnsNullForInvalidBase64AndNonJpegBytes() {
        assertNull(EventImageCache.decode(null));
        assertNull(EventImageCache.decode(""));
        assertNull(EventImageCache.decode("abc"));
        assertNull(EventImageCache.decode("****"), "invalid base64 characters");
        assertNull(EventImageCache.decode("AAAA"), "decodes to too few bytes for JPEG markers");
        assertNull(EventImageCache.decode(Base64.getEncoder()
                .encodeToString("this is not a jpeg image".getBytes(StandardCharsets.UTF_8))));
        assertNull(EventImageCache.decode(Base64.getEncoder()
                .encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A})),
                "PNG magic must not be accepted as a JPEG cover");
        // JPEG start marker but truncated: must fail cleanly rather than throw.
        assertNull(EventImageCache.decode(Base64.getEncoder()
                .encodeToString(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0})));
    }

    @Test
    void emptyCacheReportsNoImagesAndClearsCleanly() {
        EventImageCache cache = new EventImageCache();
        assertEquals(0, cache.size());
        assertNull(cache.get(1));
        cache.put(1, null);
        assertEquals(0, cache.size());
        assertNull(cache.get(1));
        cache.clear();
        assertEquals(0, cache.size());
    }
}
