package com.qrevent.registration;

import com.qrevent.ServiceException;
import com.qrevent.TestSupport;
import com.qrevent.protocol.ResponseCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageStoreTest {

    @TempDir
    Path dir;

    @Test
    void storesJpegAsNormalizedFile() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);

        String filename = store.store(Base64.getEncoder().encodeToString(TestSupport.jpegBytes()));

        assertTrue(filename.endsWith(".jpg"));
        Path stored = dir.resolve("uploads").resolve(filename);
        assertTrue(Files.isRegularFile(stored));
        BufferedImage image = ImageIO.read(stored.toFile());
        assertEquals(120, image.getWidth());
        assertEquals(90, image.getHeight());
    }

    @Test
    void acceptsPngInput() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);
        BufferedImage image = new BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);

        String filename = store.store(Base64.getEncoder().encodeToString(png.toByteArray()));

        assertTrue(Files.isRegularFile(dir.resolve("uploads").resolve(filename)));
    }

    @Test
    void rejectsInvalidBase64() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);

        ServiceException error = assertThrows(ServiceException.class, () -> store.store("not base64!"));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
    }

    @Test
    void rejectsOversizedEncodedData() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);

        ServiceException error = assertThrows(ServiceException.class,
                () -> store.store("A".repeat(ImageStore.MAX_ENCODED_LENGTH + 4)));
        assertEquals(ResponseCode.PAYLOAD_TOO_LARGE, error.getCode());
    }

    @Test
    void rejectsCorruptImage() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);

        ServiceException error = assertThrows(ServiceException.class,
                () -> store.store(Base64.getEncoder().encodeToString("not an image".getBytes())));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
    }

    @Test
    void refusesPathsOutsideUploads() throws Exception {
        ImageStore store = new ImageStore(dir.resolve("uploads"), 1);
        Path outside = dir.resolve("outside.jpg");
        Files.write(outside, new byte[]{1, 2, 3});

        assertEquals(ResponseCode.NOT_FOUND,
                assertThrows(ServiceException.class, () -> store.read("../outside.jpg")).getCode());
        store.delete("../outside.jpg");
        assertTrue(Files.exists(outside));
    }
}
