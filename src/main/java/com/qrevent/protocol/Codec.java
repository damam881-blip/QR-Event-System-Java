package com.qrevent.protocol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Wire format helpers: strict JSON, strict UTF-8, and length-prefixed frames.
 *
 * <p>Frame: a 4-byte big-endian payload length followed by that many bytes of
 * UTF-8 JSON. Empty frames are invalid and the maximum payload is 16 MiB.</p>
 */
public final class Codec {

    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_FRAME_SIZE = 16 * 1024 * 1024;

    private static final int LENGTH_PREFIX_BYTES = 4;
    private static final Gson GSON = new GsonBuilder()
            .serializeNulls()
            .disableHtmlEscaping()
            .setStrictness(Strictness.STRICT)
            .create();

    private Codec() {
    }

    // ---------- JSON ----------

    public static String toJson(Object value) {
        Objects.requireNonNull(value, "value");
        return GSON.toJson(value);
    }

    /**
     * Parses a strict JSON object. Comments, unquoted names, single quotes,
     * trailing commas, and trailing content are rejected.
     */
    public static JsonObject parseObject(String json) {
        if (json == null || json.isBlank()) {
            throw new ProtocolException("JSON payload is empty");
        }
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement element = JsonParser.parseReader(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new ProtocolException("Malformed JSON: trailing content");
            }
            if (element == null || !element.isJsonObject()) {
                throw new ProtocolException("JSON payload must be an object");
            }
            return element.getAsJsonObject();
        } catch (JsonParseException | IOException e) {
            throw new ProtocolException("Malformed JSON", e);
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (json == null || json.isBlank()) {
            throw new ProtocolException("JSON payload is empty");
        }
        try {
            T value = GSON.fromJson(json, type);
            if (value == null) {
                throw new ProtocolException("JSON payload decoded to null");
            }
            return value;
        } catch (JsonParseException e) {
            throw new ProtocolException("Malformed JSON", e);
        }
    }

    // ---------- UTF-8 ----------

    /**
     * Decodes UTF-8 strictly: malformed, overlong, and truncated sequences are
     * rejected instead of becoming replacement characters.
     */
    public static String decodeUtf8(byte[] bytes) {
        if (bytes == null) {
            throw new ProtocolException("UTF-8 payload must not be null");
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = decoder.decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException e) {
            throw new ProtocolException("Invalid UTF-8 in protocol payload", e);
        }
    }

    // ---------- Frames ----------

    public static void writeFrame(OutputStream output, byte[] payload) throws IOException {
        Objects.requireNonNull(output, "output");
        if (payload == null || payload.length == 0) {
            throw new ProtocolException("Frame payload must not be empty");
        }
        if (payload.length > MAX_FRAME_SIZE) {
            throw new ProtocolException("Frame payload exceeds " + MAX_FRAME_SIZE + " bytes");
        }
        output.write(new byte[]{
                (byte) (payload.length >>> 24),
                (byte) (payload.length >>> 16),
                (byte) (payload.length >>> 8),
                (byte) payload.length});
        output.write(payload);
        output.flush();
    }

    public static byte[] readFrame(InputStream input) throws IOException {
        Objects.requireNonNull(input, "input");
        byte[] header = new byte[LENGTH_PREFIX_BYTES];
        int headerBytes = readUpTo(input, header, 0, header.length);
        if (headerBytes == 0) {
            throw new EOFException("End of stream at frame boundary");
        }
        if (headerBytes < header.length) {
            throw new EOFException("Truncated frame header");
        }
        int length = ((header[0] & 0xFF) << 24)
                | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8)
                | (header[3] & 0xFF);
        if (length <= 0) {
            throw new ProtocolException("Invalid frame length: " + length);
        }
        if (length > MAX_FRAME_SIZE) {
            throw new ProtocolException("Frame length exceeds " + MAX_FRAME_SIZE + " bytes");
        }
        byte[] payload = new byte[length];
        if (readUpTo(input, payload, 0, length) < length) {
            throw new EOFException("Truncated frame payload");
        }
        return payload;
    }

    private static int readUpTo(InputStream input, byte[] buffer, int offset, int length)
            throws IOException {
        int total = 0;
        while (total < length) {
            int read = input.read(buffer, offset + total, length - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        return total;
    }
}
