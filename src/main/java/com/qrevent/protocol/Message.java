package com.qrevent.protocol;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The two protocol envelopes, as records.
 */
public final class Message {

    private Message() {
    }

    public record Request(int version,
                          String requestId,
                          Command command,
                          String sessionToken,
                          JsonObject payload) {
    }

    /**
     * Validates and parses one request envelope. Command names that are not in
     * the enum are kept as {@code null} so the router can answer
     * UNKNOWN_COMMAND instead of a protocol error.
     */
    public static Request parseRequest(String json) {
        JsonObject object = Codec.parseObject(json);

        JsonElement versionElement = object.get("version");
        if (versionElement == null || !versionElement.isJsonPrimitive()
                || !versionElement.getAsJsonPrimitive().isNumber()
                || versionElement.getAsInt() != Codec.PROTOCOL_VERSION) {
            throw new ProtocolException("Unsupported protocol version");
        }

        JsonElement idElement = object.get("requestId");
        if (idElement == null || !idElement.isJsonPrimitive()
                || !idElement.getAsJsonPrimitive().isString()) {
            throw new ProtocolException("requestId is required");
        }
        String requestId = idElement.getAsString();
        if (requestId.isBlank() || requestId.length() > 128) {
            throw new ProtocolException("requestId is invalid");
        }

        JsonElement commandElement = object.get("command");
        if (commandElement == null || !commandElement.isJsonPrimitive()
                || !commandElement.getAsJsonPrimitive().isString()) {
            throw new ProtocolException("command is required");
        }
        Command command = null;
        try {
            command = Command.valueOf(commandElement.getAsString());
        } catch (IllegalArgumentException ignored) {
            // Unknown command: answered by the router.
        }

        String sessionToken = null;
        JsonElement tokenElement = object.get("sessionToken");
        if (tokenElement != null && !tokenElement.isJsonNull()) {
            if (!tokenElement.isJsonPrimitive() || !tokenElement.getAsJsonPrimitive().isString()) {
                throw new ProtocolException("sessionToken must be a string or null");
            }
            sessionToken = tokenElement.getAsString();
        }

        JsonObject payload = new JsonObject();
        JsonElement payloadElement = object.get("payload");
        if (payloadElement != null && !payloadElement.isJsonNull()) {
            if (!payloadElement.isJsonObject()) {
                throw new ProtocolException("payload must be an object");
            }
            payload = payloadElement.getAsJsonObject();
        }
        return new Request(Codec.PROTOCOL_VERSION, requestId, command, sessionToken, payload);
    }

    public record Response(int version,
                           String requestId,
                           boolean success,
                           ResponseCode code,
                           String message,
                           JsonObject payload) {

        public static Response ok(String requestId, JsonObject payload) {
            return new Response(1, requestId, true, ResponseCode.OK, "OK",
                    payload == null ? new JsonObject() : payload);
        }

        public static Response error(String requestId, ResponseCode code, String message) {
            if (code == null || code == ResponseCode.OK) {
                throw new IllegalArgumentException("Error responses require a non-OK code");
            }
            return new Response(1, requestId, false, code, message, new JsonObject());
        }
    }
}
