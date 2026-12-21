package com.qrevent.protocol;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodecTest {

    @Test
    void jsonRoundTripPreservesNulls() {
        Message.Request request = new Message.Request(1, "req-1", Command.PING, null, new JsonObject());
        String json = Codec.toJson(request);

        Message.Request parsed = Codec.fromJson(json, Message.Request.class);

        assertEquals("req-1", parsed.requestId());
        assertEquals(Command.PING, parsed.command());
    }

    @Test
    void strictJsonRejectsInvalidDocuments() {
        assertThrows(ProtocolException.class, () -> Codec.parseObject("{'a': 1}"));
        assertThrows(ProtocolException.class, () -> Codec.parseObject("{\"a\": 1,}"));
        assertThrows(ProtocolException.class, () -> Codec.parseObject("{\"a\": 1} extra"));
        assertThrows(ProtocolException.class, () -> Codec.parseObject("[]"));
        assertThrows(ProtocolException.class, () -> Codec.parseObject(""));
    }

    @Test
    void utf8RejectsInvalidSequences() {
        byte[] invalid = {(byte) 0xFF, (byte) 0xFE, 0x00};
        assertThrows(ProtocolException.class, () -> Codec.decodeUtf8(invalid));
        assertEquals("hello", Codec.decodeUtf8("hello".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void framesRoundTrip() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] payload = "{\"x\":1}".getBytes(StandardCharsets.UTF_8);

        Codec.writeFrame(output, payload);

        assertEquals(new String(payload, StandardCharsets.UTF_8),
                new String(Codec.readFrame(new ByteArrayInputStream(output.toByteArray())),
                        StandardCharsets.UTF_8));
    }

    @Test
    void rejectsEmptyAndOversizedFrames() {
        assertThrows(ProtocolException.class,
                () -> Codec.writeFrame(new ByteArrayOutputStream(), new byte[0]));
        assertThrows(ProtocolException.class,
                () -> Codec.writeFrame(new ByteArrayOutputStream(), new byte[Codec.MAX_FRAME_SIZE + 1]));

        byte[] zeroLength = {0, 0, 0, 0};
        assertThrows(ProtocolException.class,
                () -> Codec.readFrame(new ByteArrayInputStream(zeroLength)));

        byte[] tooLarge = {(byte) 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        assertThrows(ProtocolException.class,
                () -> Codec.readFrame(new ByteArrayInputStream(tooLarge)));
    }

    @Test
    void truncatedFramesEndWithEof() {
        byte[] partialHeader = {0, 0};
        assertThrows(EOFException.class,
                () -> Codec.readFrame(new ByteArrayInputStream(partialHeader)));

        byte[] partialPayload = {0, 0, 0, 10, 1, 2};
        assertThrows(EOFException.class,
                () -> Codec.readFrame(new ByteArrayInputStream(partialPayload)));
    }

    @Test
    void parsesValidRequestEnvelope() {
        Message.Request request = Message.parseRequest(
                "{\"version\":1,\"requestId\":\"r1\",\"command\":\"PING\",\"payload\":{\"a\":1}}");

        assertEquals("r1", request.requestId());
        assertEquals(Command.PING, request.command());
        assertEquals(1, request.payload().get("a").getAsInt());
        assertEquals(null, request.sessionToken());
    }

    @Test
    void keepsUnknownCommandAsNull() {
        Message.Request request = Message.parseRequest(
                "{\"version\":1,\"requestId\":\"r1\",\"command\":\"NOPE\"}");

        assertEquals(null, request.command());
    }

    @Test
    void rejectsInvalidEnvelopes() {
        assertThrows(ProtocolException.class, () -> Message.parseRequest(
                "{\"version\":2,\"requestId\":\"r1\",\"command\":\"PING\"}"));
        assertThrows(ProtocolException.class, () -> Message.parseRequest(
                "{\"version\":1,\"command\":\"PING\"}"));
        assertThrows(ProtocolException.class, () -> Message.parseRequest(
                "{\"version\":1,\"requestId\":\"r1\",\"command\":\"PING\",\"sessionToken\":5}"));
        assertThrows(ProtocolException.class, () -> Message.parseRequest(
                "{\"version\":1,\"requestId\":\"r1\",\"command\":\"PING\",\"payload\":[]}"));
        assertTrue(Message.parseRequest(
                "{\"version\":1,\"requestId\":\"r1\",\"command\":\"PING\"}").payload().isEmpty());
    }
}
