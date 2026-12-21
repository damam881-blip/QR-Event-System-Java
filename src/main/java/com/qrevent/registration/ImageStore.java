package com.qrevent.registration;

import com.qrevent.ServiceException;
import com.qrevent.protocol.ResponseCode;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.Iterator;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Decodes, validates, converts, stores, and deletes payment-proof images.
 *
 * <p>Only JPEG, PNG, and WebP are accepted (detected from bytes, never from
 * client metadata). Output is an RGB JPEG (max 1800x1800, quality 0.85) saved
 * under a generated name inside the uploads directory.</p>
 */
public final class ImageStore {

    private static final Logger LOGGER = Logger.getLogger(ImageStore.class.getName());

    public static final int MAX_RAW_BYTES = 6 * 1024 * 1024;
    public static final int MAX_ENCODED_LENGTH = ((MAX_RAW_BYTES + 2) / 3) * 4;
    public static final int MAX_DIMENSION = 12_000;
    public static final long MAX_PIXELS = 40_000_000L;
    public static final int MAX_OUTPUT_DIMENSION = 1800;
    public static final float JPEG_QUALITY = 0.85f;

    private static final Set<String> ALLOWED_FORMATS = Set.of("jpeg", "jpg", "png", "webp");
    private static final Base64.Encoder ENCODER = Base64.getEncoder();
    private static final Base64.Decoder DECODER = Base64.getDecoder();

    private final Path uploadsDir;
    private final Semaphore permits;

    public ImageStore(Path uploadsDir, int maxConcurrent) throws IOException {
        Objects.requireNonNull(uploadsDir, "uploadsDir");
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be at least 1");
        }
        this.uploadsDir = uploadsDir.toAbsolutePath().normalize();
        Files.createDirectories(this.uploadsDir);
        this.permits = new Semaphore(maxConcurrent, true);
    }

    public Path uploadsDir() {
        return uploadsDir;
    }

    /**
     * Decodes strict Base64, converts the image, and stores it.
     *
     * @return the stored filename
     */
    public String store(String base64) throws ServiceException {
        byte[] raw = decodeBase64(base64);
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
        }
        try {
            return storeNewFile(convertToJpeg(raw));
        } finally {
            permits.release();
        }
    }

    /**
     * Reads a stored proof, refusing any name that escapes the uploads
     * directory.
     */
    public byte[] read(String storedName) throws ServiceException {
        Path path = resolveStored(storedName);
        try {
            if (!Files.isRegularFile(path)) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Payment proof not found");
            }
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Unable to read payment proof");
        }
    }

    /**
     * Deletes a stored proof only when it is a direct child of the uploads
     * directory.
     */
    public void delete(String storedName) {
        if (storedName == null || storedName.isBlank()) {
            return;
        }
        Path candidate = uploadsDir.resolve(storedName).normalize();
        if (!candidate.startsWith(uploadsDir) || candidate.equals(uploadsDir)
                || candidate.getParent() == null || !candidate.getParent().equals(uploadsDir)) {
            LOGGER.log(Level.WARNING, "Refused to delete payment proof outside the uploads directory");
            return;
        }
        try {
            Files.deleteIfExists(candidate);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to delete a stored payment proof");
        }
    }

    private Path resolveStored(String storedName) throws ServiceException {
        if (storedName == null || storedName.isBlank()
                || storedName.contains("/") || storedName.contains("\\") || storedName.contains("..")) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Payment proof not found");
        }
        Path path = uploadsDir.resolve(storedName).normalize();
        if (!path.startsWith(uploadsDir) || path.equals(uploadsDir)
                || path.getParent() == null || !path.getParent().equals(uploadsDir)) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Payment proof not found");
        }
        return path;
    }

    private static byte[] decodeBase64(String encoded) throws ServiceException {
        if (encoded == null || encoded.isEmpty()) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR, "Payment proof data is required");
        }
        if (encoded.length() > MAX_ENCODED_LENGTH) {
            throw new ServiceException(ResponseCode.PAYLOAD_TOO_LARGE, "Payment proof exceeds the 6 MiB limit");
        }
        if (!canonicalBase64(encoded)) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR, "Invalid Base64 payment proof");
        }
        byte[] decoded;
        try {
            decoded = DECODER.decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR, "Invalid Base64 payment proof");
        }
        if (!ENCODER.encodeToString(decoded).equals(encoded)) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR, "Invalid Base64 payment proof");
        }
        if (decoded.length == 0) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR, "Payment proof data is required");
        }
        if (decoded.length > MAX_RAW_BYTES) {
            throw new ServiceException(ResponseCode.PAYLOAD_TOO_LARGE, "Payment proof exceeds the 6 MiB limit");
        }
        return decoded;
    }

    private static boolean canonicalBase64(String encoded) {
        int length = encoded.length();
        if (length == 0 || length % 4 != 0) {
            return false;
        }
        int padding = encoded.charAt(length - 1) == '=' ? (encoded.charAt(length - 2) == '=' ? 2 : 1) : 0;
        int dataEnd = length - padding;
        for (int i = 0; i < dataEnd; i++) {
            char c = encoded.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '+' || c == '/')) {
                return false;
            }
        }
        for (int i = dataEnd; i < length; i++) {
            if (encoded.charAt(i) != '=') {
                return false;
            }
        }
        return true;
    }

    private static byte[] convertToJpeg(byte[] raw) throws ServiceException {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
            if (input == null) {
                throw invalidImage();
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                if (knownUnsupportedFormat(raw)) {
                    throw unsupported();
                }
                throw invalidImage();
            }
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (format == null || !ALLOWED_FORMATS.contains(format.toLowerCase(Locale.ROOT))) {
                    throw unsupported();
                }
                reader.setInput(input, true, true);
                int width = dimension(reader, true);
                int height = dimension(reader, false);
                checkDimensions(width, height);

                BufferedImage source;
                try {
                    ImageReadParam param = reader.getDefaultReadParam();
                    source = reader.read(0, param);
                } catch (IOException | RuntimeException e) {
                    throw invalidImage();
                }
                if (source == null) {
                    throw invalidImage();
                }
                checkDimensions(source.getWidth(), source.getHeight());
                return encodeJpeg(renderRgb(source));
            } catch (ServiceException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw invalidImage();
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw invalidImage();
        }
    }

    private static int dimension(ImageReader reader, boolean width) throws ServiceException {
        try {
            return width ? reader.getWidth(0) : reader.getHeight(0);
        } catch (IOException | RuntimeException e) {
            throw invalidImage();
        }
    }

    private static void checkDimensions(int width, int height) throws ServiceException {
        if (width <= 0 || height <= 0) {
            throw invalidImage();
        }
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR,
                    "Image dimensions exceed the " + MAX_DIMENSION + " pixel limit");
        }
        if ((long) width * height > MAX_PIXELS) {
            throw new ServiceException(ResponseCode.VALIDATION_ERROR,
                    "Image pixel count exceeds the " + (MAX_PIXELS / 1_000_000) + " megapixel limit");
        }
    }

    private static BufferedImage renderRgb(BufferedImage source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int targetWidth = width;
        int targetHeight = height;
        if (width > MAX_OUTPUT_DIMENSION || height > MAX_OUTPUT_DIMENSION) {
            double scale = Math.min((double) MAX_OUTPUT_DIMENSION / width,
                    (double) MAX_OUTPUT_DIMENSION / height);
            targetWidth = Math.min(MAX_OUTPUT_DIMENSION, Math.max(1, (int) Math.round(width * scale)));
            targetHeight = Math.min(MAX_OUTPUT_DIMENSION, Math.max(1, (int) Math.round(height * scale)));
        }
        BufferedImage rgb = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, targetWidth, targetHeight);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    targetWidth == width && targetHeight == height
                            ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
                            : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }
        return rgb;
    }

    private static byte[] encodeJpeg(BufferedImage image) throws ServiceException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Image processor is unavailable");
        }
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException | RuntimeException e) {
            throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Failed to process payment proof image");
        } finally {
            writer.dispose();
        }
    }

    private String storeNewFile(byte[] jpeg) throws ServiceException {
        for (int attempt = 0; attempt < 3; attempt++) {
            String filename = UUID.randomUUID().toString().replace("-", "") + ".jpg";
            Path target = uploadsDir.resolve(filename).normalize();
            if (!target.startsWith(uploadsDir) || target.getParent() == null
                    || !target.getParent().equals(uploadsDir)) {
                throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Failed to store payment proof");
            }
            try {
                Files.write(target, jpeg, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                return filename;
            } catch (FileAlreadyExistsException e) {
                // UUID collision: try another name.
            } catch (IOException e) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                    // Best effort.
                }
                throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Failed to store payment proof");
            }
        }
        throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Failed to store payment proof");
    }

    private static boolean knownUnsupportedFormat(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return false;
        }
        if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
            return true; // GIF
        }
        if (bytes[0] == 'B' && bytes[1] == 'M') {
            return true; // BMP
        }
        if ((bytes[0] == 'I' && bytes[1] == 'I' && bytes[2] == 0x2A && bytes[3] == 0)
                || (bytes[0] == 'M' && bytes[1] == 'M' && bytes[2] == 0 && bytes[3] == 0x2A)) {
            return true; // TIFF
        }
        if (bytes[0] == 0 && bytes[1] == 0 && (bytes[2] == 1 || bytes[2] == 2) && bytes[3] == 0) {
            return true; // ICO/CUR
        }
        return bytes.length >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p';
    }

    private static ServiceException unsupported() {
        return new ServiceException(ResponseCode.UNSUPPORTED_MEDIA_TYPE,
                "Unsupported image format (allowed: JPG, PNG, WebP)");
    }

    private static ServiceException invalidImage() {
        return new ServiceException(ResponseCode.VALIDATION_ERROR,
                "Invalid or corrupt image (allowed: JPG, PNG, WebP)");
    }
}
