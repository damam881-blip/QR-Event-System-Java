package com.qrevent.tickets;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.qrevent.ServiceException;
import com.qrevent.protocol.ResponseCode;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QrTicketsTest {

    @Test
    void encodesAndParsesTheAttendeeToken() throws Exception {
        String content = QrTickets.encode("abc123");

        assertEquals("QREVENT:TICKET:abc123", content);
        assertEquals("abc123", QrTickets.parse(content));
    }

    @Test
    void rejectsNonTicketContent() {
        assertEquals(ResponseCode.VALIDATION_ERROR,
                assertThrows(ServiceException.class, () -> QrTickets.parse("https://example.com")).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR,
                assertThrows(ServiceException.class, () -> QrTickets.parse("QREVENT:TICKET:")).getCode());
    }

    @Test
    void qrImageCanBeDecodedBack() throws Exception {
        byte[] png = QrTickets.qrPng(QrTickets.encode("token-123"), 300);

        BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(
                new BufferedImageLuminanceSource(ImageIO.read(new ByteArrayInputStream(png)))));
        Result result = new MultiFormatReader().decode(bitmap);

        assertEquals("QREVENT:TICKET:token-123", result.getText());
    }

    @Test
    void ticketImageIsAValidPng() throws Exception {
        byte[] png = QrTickets.ticketPng("Event", "Ahmed Ali", "token-123");

        var image = ImageIO.read(new ByteArrayInputStream(png));
        assertTrue(image.getWidth() >= 500);
        assertTrue(image.getHeight() >= 600);
    }
}
