package com.whatsapp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class WhatsAppClientTest {

    private HttpServer server;
    private String baseUrl;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void testFormatRecipientJidSanitizesPhoneNumber() {
        assertEquals("447557986809@s.whatsapp.net", WhatsAppClient.formatRecipientJid("+44 7557-986809"));
        assertEquals("447557986809@s.whatsapp.net", WhatsAppClient.formatRecipientJid("447557986809"));
        assertEquals("12345@g.us", WhatsAppClient.formatRecipientJid("12345@g.us"));
        assertThrows(IllegalArgumentException.class, () -> WhatsAppClient.formatRecipientJid("---"));
    }

    @Test
    public void testCheckStatusConnectedAndDiscoversDeviceId() {
        server.createContext("/devices", exchange -> respond(exchange, 200, """
                {
                  "code": "SUCCESS",
                  "results": {
                    "data": [
                      {"device_id": "primary-dev", "is_connected": true, "is_logged_in": true, "jid": "447557986809@s.whatsapp.net"}
                    ]
                  }
                }
                """));
        AtomicReference<String> receivedDeviceHeader = new AtomicReference<>();
        server.createContext("/app/status", exchange -> {
            receivedDeviceHeader.set(exchange.getRequestHeaders().getFirst("X-Device-Id"));
            respond(exchange, 200, """
                    {
                      "code": "SUCCESS",
                      "message": "Get status successfully",
                      "results": {
                        "is_connected": true,
                        "is_logged_in": true,
                        "jid": "447557986809:12@s.whatsapp.net"
                      }
                    }
                    """);
        });
        server.start();

        WhatsAppClient client = new WhatsAppClient(baseUrl);
        WhatsAppClient.ConnectionStatus status = client.checkStatus();

        assertTrue(status.reachable());
        assertTrue(status.isReady());
        assertEquals("primary-dev", status.deviceId());
        assertEquals("primary-dev", receivedDeviceHeader.get());
        assertEquals("447557986809:12@s.whatsapp.net", status.jid());
    }

    @Test
    public void testCheckStatusNotLoggedIn() {
        server.createContext("/devices", exchange -> respond(exchange, 200, "{\"code\":\"SUCCESS\",\"results\":[]}"));
        server.createContext("/app/devices", exchange -> respond(exchange, 200, "{\"code\":\"SUCCESS\",\"results\":[]}"));
        server.createContext("/app/status", exchange -> respond(exchange, 200, """
                {
                  "code": "SUCCESS",
                  "message": "Not logged in",
                  "results": {
                    "is_connected": true,
                    "is_logged_in": false
                  }
                }
                """));
        server.start();

        WhatsAppClient client = new WhatsAppClient(baseUrl);
        WhatsAppClient.ConnectionStatus status = client.checkStatus();

        assertTrue(status.reachable());
        assertFalse(status.isReady());
        assertFalse(client.isConnected());
    }

    @Test
    public void testSendMessageSuccessWithDeviceIdAndBasicAuth() throws Exception {
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> deviceHeader = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();

        server.createContext("/send/message", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            deviceHeader.set(exchange.getRequestHeaders().getFirst("X-Device-Id"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, """
                    {
                      "code": "SUCCESS",
                      "message": "Success send message",
                      "results": {
                        "message_id": "3EB0TEST123",
                        "status": "SENT"
                      }
                    }
                    """);
        });
        server.start();

        WhatsAppClient client = new WhatsAppClient(baseUrl, "dev-1", "admin:secret");
        WhatsAppClient.SendResult result = client.sendMessage("+44 7557 986809", "Hello GOWA");

        assertEquals("3EB0TEST123", result.messageId());
        assertEquals("SENT", result.status());
        assertEquals("dev-1", deviceHeader.get());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("admin:secret".getBytes(StandardCharsets.UTF_8)),
                authHeader.get());

        JsonNode sentJson = mapper.readTree(requestBody.get());
        assertEquals("447557986809@s.whatsapp.net", sentJson.path("phone").asText());
        assertEquals("Hello GOWA", sentJson.path("message").asText());
    }

    @Test
    public void testSendMessageThrowsOnHttpError() {
        server.createContext("/send/message", exchange -> respond(exchange, 500, """
                {
                  "code": "INTERNAL_SERVER_ERROR",
                  "message": "WhatsApp client is not logged in"
                }
                """));
        server.start();

        WhatsAppClient client = new WhatsAppClient(baseUrl, "dev-1", null);
        IOException ex = assertThrows(IOException.class, () -> client.sendMessage("447557986809", "Hello"));
        assertTrue(ex.getMessage().contains("500"));
        assertTrue(ex.getMessage().contains("not logged in"));
    }

    @Test
    public void testSendMessageThrowsOnApiErrorCodeEvenWith200() {
        server.createContext("/send/message", exchange -> respond(exchange, 200, """
                {
                  "code": "ERROR",
                  "message": "Recipient not on WhatsApp"
                }
                """));
        server.start();

        WhatsAppClient client = new WhatsAppClient(baseUrl, "dev-1", null);
        IOException ex = assertThrows(IOException.class, () -> client.sendMessage("447557986809", "Hello"));
        assertTrue(ex.getMessage().contains("Recipient not on WhatsApp"));
    }

    @Test
    public void testSendMessageRejectsBlankInputs() {
        WhatsAppClient client = new WhatsAppClient(baseUrl);
        assertThrows(IllegalArgumentException.class, () -> client.sendMessage("", "Hello"));
        assertThrows(IllegalArgumentException.class, () -> client.sendMessage("447557986809", "   "));
    }

    @Test
    public void testCheckStatusWhenServerUnreachable() {
        // Start and immediately stop so the bound ServerSocket is genuinely closed
        server.start();
        server.stop(0);
        server = null;

        WhatsAppClient client = new WhatsAppClient(baseUrl);
        WhatsAppClient.ConnectionStatus status = client.checkStatus();

        assertFalse(status.reachable());
        assertFalse(status.isReady());
    }

    private static void respond(HttpExchange exchange, int statusCode, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (var os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
