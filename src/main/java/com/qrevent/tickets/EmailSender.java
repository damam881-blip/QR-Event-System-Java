package com.qrevent.tickets;

import com.qrevent.Config;
import jakarta.activation.DataHandler;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Sends ticket emails. The SMTP implementation is used only when
 * {@code mail.enabled=true}; otherwise a logging no-op keeps the system
 * runnable without a mail server.
 */
public interface EmailSender {

    void sendTicket(String eventName, String to, String attendeeName, byte[] ticketPng)
            throws MessagingException;

    static EmailSender from(Config config) {
        return config.mailEnabled ? new Smtp(config) : new Disabled();
    }

    final class Disabled implements EmailSender {

        private static final Logger LOGGER = Logger.getLogger(Disabled.class.getName());

        @Override
        public void sendTicket(String eventName, String to, String attendeeName, byte[] ticketPng) {
            LOGGER.info("Mail is disabled; ticket email was not sent");
        }
    }

    final class Smtp implements EmailSender {

        private final Config config;
        private final Session session;

        Smtp(Config config) {
            this.config = config;
            Properties properties = new Properties();
            properties.put("mail.smtp.host", config.mailHost);
            properties.put("mail.smtp.port", String.valueOf(config.mailPort));
            properties.put("mail.smtp.auth", String.valueOf(!config.mailUsername.isBlank()));
            if (config.mailSsl) {
                properties.put("mail.smtp.ssl.enable", "true");
            } else {
                properties.put("mail.smtp.starttls.enable", "true");
            }
            Authenticator authenticator = config.mailUsername.isBlank() ? null : new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(config.mailUsername, config.mailPassword);
                }
            };
            this.session = Session.getInstance(properties, authenticator);
        }

        @Override
        public void sendTicket(String eventName, String to, String attendeeName, byte[] ticketPng)
                throws MessagingException {
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress(config.mailFrom));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
            message.setSubject(eventName + " - your ticket", StandardCharsets.UTF_8.name());

            MimeBodyPart text = new MimeBodyPart();
            text.setText("Hello " + attendeeName + ",\n\n"
                    + "Your registration for " + eventName + " is confirmed.\n"
                    + "Your ticket QR is attached. Show it at the entrance.\n", StandardCharsets.UTF_8.name());

            MimeBodyPart attachment = new MimeBodyPart();
            attachment.setDataHandler(new DataHandler(new ByteArrayDataSource(ticketPng, "image/png")));
            attachment.setFileName("ticket.png");

            MimeMultipart multipart = new MimeMultipart();
            multipart.addBodyPart(text);
            multipart.addBodyPart(attachment);
            message.setContent(multipart);

            Transport.send(message);
        }
    }
}
