package com.tapoviewer.ui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link WhatsAppAlertService} and its integration with {@link AlarmManager}.
 * Uses a local embedded {@link HttpServer} to verify GOWA REST protocol compliance,
 * multipart snapshot delivery, text fallback, and strict 1-per-minute rate limiting.
 */
public class WhatsAppAlertServiceTest {

    @Test
    public void testCheckStatusAndDeviceAutoDiscovery(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        AtomicReference<String> seenDeviceHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/devices", ex -> sendJson(ex, 200,
                "{\"results\":[{\"device_id\":\"dev-42\",\"is_connected\":true,\"is_logged_in\":true}]}"));
        server.createContext("/app/status", ex -> {
            seenDeviceHeader.set(ex.getRequestHeaders().getFirst("X-Device-Id"));
            sendJson(ex, 200, "{\"results\":{\"is_connected\":true,\"is_logged_in\":true,\"jid\":\"12345@s.whatsapp.net\"}}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, null, null, 60_000L, accountsFile, null);
        try {
            WhatsAppAlertService.GowaStatus status = svc.checkStatus();
            assertTrue(status.reachable());
            assertTrue(status.ready());
            assertEquals("dev-42", status.deviceId());
            assertEquals("dev-42", seenDeviceHeader.get());
            assertEquals(2, svc.getRecipients().size());
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testSendSnapshotImageMultipartAndOnePerMinuteRateLimit(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        List<String> imageBodies = Collections.synchronizedList(new ArrayList<>());
        List<String> contentTypes = Collections.synchronizedList(new ArrayList<>());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/devices", ex -> sendJson(ex, 200,
                "{\"results\":[{\"device_id\":\"dev-1\",\"is_connected\":true}]}"));
        server.createContext("/send/image", ex -> {
            contentTypes.add(ex.getRequestHeaders().getFirst("Content-Type"));
            byte[] body = ex.getRequestBody().readAllBytes();
            imageBodies.add(new String(body, StandardCharsets.ISO_8859_1));
            sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"message\":\"Sent\"}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "dev-1", null, 60_000L, accountsFile, null);
        try {
            assertFalse(svc.isEnabled(), "WhatsApp alerts must be off by default.");
            assertFalse(svc.submitAlert("Ollie's Room", "FFT 3.2Hz", new byte[]{1, 2, 3}, 100_000L),
                    "Disabled service must not submit alerts.");

            svc.setEnabled(true);
            byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x11, 0x22};

            // Deliver synchronously to verify multipart payload
            assertTrue(svc.deliverAlertBlocking("Ollie's Room", "Corroborated FFT 3.2Hz + TX 0.96", fakeJpeg, 100_000L));
            assertEquals(2, imageBodies.size(), "Both recipients should receive the snapshot alert.");
            assertTrue(contentTypes.get(0).startsWith("multipart/form-data; boundary="));
            assertTrue(imageBodies.get(0).contains("447000000001@s.whatsapp.net"));
            assertTrue(imageBodies.get(0).contains("SEIZURE ALERT - Ollie's Room"));
            assertTrue(imageBodies.get(0).contains("filename=\"seizure_alert.jpg\""));
            assertTrue(imageBodies.get(1).contains("447000000002@s.whatsapp.net"));

            // Strict 1-message-per-minute global rate limit
            assertTrue(svc.submitAlert("Ollie's Room", "Test 1", fakeJpeg, 200_000L));
            assertFalse(svc.submitAlert("Ollie's Room", "Test 2 (30s later)", fakeJpeg, 230_000L),
                    "Second alert within 60s must be rate-limited.");
            assertFalse(svc.submitAlert("Cinema Room", "Test 3 (59s later, other cam)", fakeJpeg, 259_999L),
                    "Global 1/min cap must block alerts within 60s across cameras.");
            assertTrue(svc.submitAlert("Ollie's Room", "Test 4 (60s later)", fakeJpeg, 260_000L),
                    "Alert at exactly 60s must be allowed.");
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testImageEndpointFailureFallsBackToTextMessage(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        AtomicInteger imageAttempts = new AtomicInteger();
        List<String> textBodies = Collections.synchronizedList(new ArrayList<>());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send/image", ex -> {
            imageAttempts.incrementAndGet();
            sendJson(ex, 500, "{\"code\":\"INTERNAL_ERROR\",\"message\":\"image unsupported\"}");
        });
        server.createContext("/send/message", ex -> {
            textBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"message\":\"Sent\"}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "dev-1", null, 60_000L, accountsFile, null);
        try {
            svc.setEnabled(true);
            assertTrue(svc.deliverAlertBlocking("Hallway", "FFT Clonic 3.0Hz", new byte[]{1, 2, 3, 4}, 100_000L));
            assertEquals(2, imageAttempts.get());
            assertEquals(2, textBodies.size(), "Must fall back to /send/message for every recipient.");
            assertTrue(textBodies.get(0).contains("SEIZURE ALERT - Hallway"));
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testAlarmManagerRespectsSnoozeAndIgnoresLocalMute(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        WhatsAppAlertService svc = new WhatsAppAlertService(
                "http://127.0.0.1:1", "dev-1", null, 60_000L, accountsFile, null);
        AlarmManager am = new AlarmManager();
        am.setWhatsAppAlertService(svc);
        try {
            assertFalse(am.shouldCaptureWhatsAppSnapshot(), "Off by default.");

            svc.setEnabled(true);
            assertTrue(am.shouldCaptureWhatsAppSnapshot());

            // Local speaker mute must NOT disable remote WhatsApp alerts
            am.setMuted(true);
            assertTrue(am.shouldCaptureWhatsAppSnapshot(), "Local Mute should not block WhatsApp alerts.");

            // Snooze 2m MUST suppress WhatsApp alerts
            am.snoozeMinutes(2);
            assertFalse(am.shouldCaptureWhatsAppSnapshot(), "Snooze must pause WhatsApp alerts.");

            am.clearSnooze();
            assertTrue(am.shouldCaptureWhatsAppSnapshot());
        } finally {
            am.shutdown();
        }
    }

    @Test
    public void testUnreachableGowaReportsOfflineGracefully(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        // Port 1 on localhost refuses connections immediately
        WhatsAppAlertService svc = new WhatsAppAlertService(
                "http://127.0.0.1:1", null, null, 60_000L, accountsFile, null);
        try {
            WhatsAppAlertService.GowaStatus status = svc.checkStatus();
            assertFalse(status.reachable());
            assertFalse(status.ready());
            assertNotNull(status.detail());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    public void testCheckStatusFallsBackToDevicesWhenAppStatusReturns404(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/status", ex -> sendJson(ex, 404, "{\"error\":\"404 page not found\"}"));
        server.createContext("/devices", ex -> sendJson(ex, 200,
                "{\"code\":\"SUCCESS\",\"message\":\"List devices\",\"results\":{\"data\":[{"
                        + "\"id\":\"Primary\",\"state\":\"logged_in\",\"jid\":\"447000000001@s.whatsapp.net\""
                        + "}],\"pagination\":{\"limit\":0,\"offset\":0,\"total\":1}}}"));
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, null, null, 60_000L, accountsFile, null);
        try {
            WhatsAppAlertService.GowaStatus status = svc.checkStatus();
            assertTrue(status.reachable(), "GOWA should be reported reachable.");
            assertTrue(status.ready(), "Logged-in device from /devices must report ready=true (green) even when /app/status returns 404.");
            assertEquals("Primary", status.deviceId());
            assertEquals("Connected", status.detail());
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testEnsureGowaRunningWaitsThroughConnectingStateUntilLoggedIn(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        AtomicReference<String> currentState = new AtomicReference<>("disconnected");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/status", ex -> sendJson(ex, 404, "{\"error\":\"not found\"}"));
        AtomicInteger devicesCalls = new AtomicInteger();
        server.createContext("/devices", ex -> {
            String state = currentState.get();
            if ("connecting_then_login".equals(state)) {
                // First few polls return connecting; once polled a couple times, switch to logged_in
                state = (devicesCalls.incrementAndGet() <= 2) ? "connecting" : "logged_in";
            }
            sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"results\":{\"data\":[{"
                    + "\"id\":\"Primary\",\"state\":\"" + state + "\"}]}}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "Primary", null, 60_000L, accountsFile, null);
        try {
            // Disconnected state must stay amber (reachable=true, ready=false)
            WhatsAppAlertService.GowaStatus disconnected = svc.checkStatus();
            assertTrue(disconnected.reachable());
            assertFalse(disconnected.ready());

            // Connecting state must also report ready=false on a single check...
            currentState.set("connecting");
            WhatsAppAlertService.GowaStatus connecting = svc.checkStatus();
            assertTrue(connecting.reachable());
            assertFalse(connecting.ready());
            assertTrue(connecting.detail().toLowerCase().contains("connecting"));

            // ...and ensureGowaRunning() should wait briefly through "connecting" until "logged_in" arrives
            currentState.set("connecting_then_login");
            WhatsAppAlertService.GowaStatus ready = svc.ensureGowaRunning();
            assertTrue(ready.reachable());
            assertTrue(ready.ready(), "ensureGowaRunning should wait for transient connecting state to reach logged_in.");
            assertEquals("Primary", ready.deviceId());
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testConcurrentSubmitAlertEnforcesStrictOnePerMinuteUnderRace(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        AtomicInteger sentRequests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send/message", ex -> {
            sentRequests.incrementAndGet();
            sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"message\":\"Sent\"}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "dev-1", null, 60_000L, accountsFile, null);
        try {
            svc.setEnabled(true);
            int threads = 8;
            java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch doneGate = new java.util.concurrent.CountDownLatch(threads);
            AtomicInteger accepted = new AtomicInteger();
            long sharedNowMs = 500_000L;

            for (int i = 0; i < threads; i++) {
                final int camIdx = i;
                new Thread(() -> {
                    try {
                        startGate.await();
                        if (svc.submitAlert("Cam-" + camIdx, "FFT 3.2Hz", null, sharedNowMs)) {
                            accepted.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                    } finally {
                        doneGate.countDown();
                    }
                }).start();
            }
            startGate.countDown();
            assertTrue(doneGate.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, accepted.get(), "Exactly ONE alert must pass the atomic 1/min gate under 8-thread contention.");

            // Wait for async worker to deliver to both recipients
            long deadline = System.currentTimeMillis() + 3000;
            while (sentRequests.get() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(2, sentRequests.get());
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testDeliveryFailureResetsCooldownForFastRetryAndAuthFailureHandled(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        AtomicReference<String> seenAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/status", ex -> {
            seenAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            sendJson(ex, 401, "{\"error\":\"unauthorized\"}");
        });
        server.createContext("/send/message", ex -> sendJson(ex, 503, "{\"code\":\"ERROR\",\"message\":\"down\"}"));
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "dev-1", "admin:secret123", 60_000L, accountsFile, null);
        try {
            WhatsAppAlertService.GowaStatus authFail = svc.checkStatus();
            assertTrue(authFail.reachable());
            assertFalse(authFail.ready());
            assertTrue(authFail.detail().contains("401"));
            assertNotNull(seenAuth.get());
            assertTrue(seenAuth.get().startsWith("Basic "));

            svc.setEnabled(true);
            // Total delivery failure triggers short FAILURE_RETRY_BACKOFF_MS (15s) instead of full 60s lockout
            assertTrue(svc.submitAlert("Hallway", "Test", null, 1_000_000L));
            assertFalse(svc.deliverAlertBlocking("Hallway", "Test", null, 1_000_000L));
            assertFalse(svc.canSendNow(1_010_000L), "Still within 15s failure retry backoff.");
            assertTrue(svc.canSendNow(1_016_000L), "Should allow retry after 15s failure backoff instead of 60s.");
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testEnsureGowaRunningHandlesMissingAndCrashingStartScriptAndAsyncToggle(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);

        // 1. Missing start script -> graceful offline status
        WhatsAppAlertService missingScript = new WhatsAppAlertService(
                "http://127.0.0.1:1", null, null, 60_000L, accountsFile, tempDir.resolve("does-not-exist.sh"));
        try {
            WhatsAppAlertService.GowaStatus st = missingScript.ensureGowaRunning();
            assertFalse(st.reachable());
            assertTrue(st.detail().contains("not found"));
        } finally {
            missingScript.shutdown();
        }

        // 2. Start script that exits immediately with non-zero code -> detected on first poll
        Path failingScript = tempDir.resolve("fail-gowa.sh");
        Files.writeString(failingScript, "#!/bin/bash\nexit 42\n", StandardCharsets.UTF_8);
        failingScript.toFile().setExecutable(true);

        WhatsAppAlertService crashSvc = new WhatsAppAlertService(
                "http://127.0.0.1:1", null, null, 60_000L, accountsFile, failingScript);
        try {
            java.util.concurrent.CountDownLatch cbLatch = new java.util.concurrent.CountDownLatch(1);
            AtomicReference<WhatsAppAlertService.GowaStatus> asyncResult = new AtomicReference<>();
            crashSvc.setEnabledAsync(true, st -> {
                asyncResult.set(st);
                cbLatch.countDown();
            });
            assertTrue(cbLatch.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertNotNull(asyncResult.get());
            assertFalse(asyncResult.get().reachable());
            assertTrue(asyncResult.get().detail().contains("42"));

            // Disabling asynchronously invokes callback immediately with Disabled
            AtomicReference<WhatsAppAlertService.GowaStatus> disableResult = new AtomicReference<>();
            crashSvc.setEnabledAsync(false, disableResult::set);
            assertNotNull(disableResult.get());
            assertEquals("Disabled", disableResult.get().detail());
            assertFalse(crashSvc.isEnabled());
        } finally {
            crashSvc.shutdown();
        }
    }

    @Test
    public void testFormattingAndStaleDeviceAndEmptyDevicesEdgeCases(@TempDir Path tempDir) throws Exception {
        assertEquals("447000000001@s.whatsapp.net", WhatsAppAlertService.formatRecipientJid("+44 7000-000001"));
        assertEquals("already@s.whatsapp.net", WhatsAppAlertService.formatRecipientJid(" already@s.whatsapp.net "));
        assertThrows(IllegalArgumentException.class, () -> WhatsAppAlertService.formatRecipientJid("abc"));

        String fallbackMsg = WhatsAppAlertService.formatAlertText(null, "  ");
        assertTrue(fallbackMsg.contains("SEIZURE ALERT - Camera"));
        assertTrue(fallbackMsg.contains("Confirmed seizure activity detected"));

        // Corrupt accounts.json handled gracefully
        Path badAccounts = tempDir.resolve("bad_accounts.json");
        Files.writeString(badAccounts, "{ invalid json", StandardCharsets.UTF_8);

        // Empty /devices list reports "No WhatsApp device linked yet"
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/status", ex -> sendJson(ex, 404, "{}"));
        server.createContext("/devices", ex -> sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"results\":{\"data\":[]}}"));
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "stale-id", null, 60_000L, badAccounts, null);
        try {
            assertTrue(svc.getRecipients().isEmpty());
            WhatsAppAlertService.GowaStatus status = svc.checkStatus();
            assertTrue(status.reachable());
            assertFalse(status.ready());
            assertTrue(status.detail().contains("No WhatsApp device linked"));
            assertFalse(svc.deliverAlertBlocking("Cam", "Reason", null, 100_000L),
                    "Delivery with zero recipients must return false cleanly.");
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testSeizureAlertsRouteToMonitorAlertsGroupAndStatusToMonitorStatusGroup(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        List<String> textBodies = Collections.synchronizedList(new ArrayList<>());
        List<String> imageBodies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger groupListCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user/my/groups", ex -> {
            groupListCalls.incrementAndGet();
            sendJson(ex, 200, "{\"code\":\"SUCCESS\",\"results\":{\"data\":["
                    + "{\"jid\":\"111@g.us\",\"name\":\"Monitor Alerts\",\"participant_count\":1},"
                    + "{\"jid\":\"222@g.us\",\"name\":\"Monitor Status\",\"participant_count\":1},"
                    + "{\"jid\":\"333@g.us\",\"name\":\"Other Group\",\"participant_count\":6}"
                    + "],\"pagination\":{}}}");
        });
        server.createContext("/send/message", ex -> {
            textBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"code\":\"SUCCESS\"}");
        });
        server.createContext("/send/image", ex -> {
            imageBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            sendJson(ex, 200, "{\"code\":\"SUCCESS\"}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "Primary", null, 60_000L, accountsFile, null);
        try {
            svc.setAlertsGroupName("monitor alerts"); // case-insensitive match
            svc.setStatusGroupName("Monitor Status");
            svc.setEnabled(true);

            List<WhatsAppAlertService.WhatsAppGroup> groups = svc.listGroups();
            assertEquals(3, groups.size());
            assertEquals(java.util.Optional.of("111@g.us"), svc.resolveGroupJid("Monitor Alerts"));
            assertEquals(java.util.Optional.of("999@g.us"), svc.resolveGroupJid("999@g.us"), "Explicit JID passes through");
            assertTrue(svc.isGroupResolved("Monitor Status"));

            // Seizure alert -> exactly one send to the Monitor Alerts group (not to the 2 direct contacts)
            assertTrue(svc.deliverAlertBlocking("Ollie's Room", "[Ollie] FFT 3.1Hz", new byte[]{1, 2, 3}, 100_000L));
            assertEquals(1, imageBodies.size());
            assertTrue(imageBodies.get(0).contains("111@g.us"));
            assertFalse(imageBodies.get(0).contains("447000000001"));

            // Status message -> Monitor Status group only, via the separate status path
            assertTrue(svc.deliverStatusBlocking("💚 Monitor Health — test"));
            assertEquals(1, textBodies.size());
            assertTrue(textBodies.get(0).contains("222@g.us"));
            assertTrue(textBodies.get(0).contains("Monitor Health"));

            // Status traffic never consumes the 1/min seizure alert slot
            assertTrue(svc.submitStatusMessage("status 1"));
            assertTrue(svc.submitStatusMessage("status 2"));
            assertTrue(svc.submitAlert("Kitchen", "FFT", null, 500_000L),
                    "Seizure alert must not be rate-limited by status messages.");

            // Cached group lookups don't hammer GOWA
            int callsBefore = groupListCalls.get();
            svc.resolveGroupJid("Monitor Alerts");
            svc.resolveGroupJid("Monitor Status");
            assertEquals(callsBefore, groupListCalls.get());

            // Synchronous status (shutdown notice) completes within timeout
            assertTrue(svc.sendStatusMessageSync("⚪ stopped", 3000L));
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void testMissingAlertsGroupFallsBackToDirectContactsAndMissingStatusGroupIsSkipped(@TempDir Path tempDir) throws Exception {
        Path accountsFile = writeSampleAccounts(tempDir);
        List<String> textBodies = Collections.synchronizedList(new ArrayList<>());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user/my/groups", ex -> sendJson(ex, 200,
                "{\"code\":\"SUCCESS\",\"results\":{\"data\":[{\"jid\":\"333@g.us\",\"name\":\"Other Group\"}]}}"));
        server.createContext("/send/message", ex -> {
            textBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"code\":\"SUCCESS\"}");
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        WhatsAppAlertService svc = new WhatsAppAlertService(url, "Primary", null, 60_000L, accountsFile, null);
        try {
            svc.setAlertsGroupName("Monitor Alerts");
            svc.setStatusGroupName("Monitor Status");
            svc.setEnabled(true);

            // Fail-safe: alerts group missing -> still reaches both caregivers directly
            assertTrue(svc.deliverAlertBlocking("Hallway", "FFT", null, 100_000L));
            assertEquals(2, textBodies.size());
            assertTrue(textBodies.get(0).contains("447000000001@s.whatsapp.net"));

            // Status group missing -> skipped quietly (never spills into direct chats), callback gets false
            textBodies.clear();
            assertFalse(svc.deliverStatusBlocking("💚 Monitor Health"));
            assertTrue(textBodies.isEmpty());
            java.util.concurrent.CompletableFuture<Boolean> cbResult = new java.util.concurrent.CompletableFuture<>();
            assertTrue(svc.submitStatusMessage("💚 Callback test", cbResult::complete));
            assertFalse(cbResult.get(3, java.util.concurrent.TimeUnit.SECONDS),
                    "Delivery callback must receive false when status group is missing.");

            // Disabled -> status not accepted
            svc.setEnabled(false);
            assertFalse(svc.submitStatusMessage("x"));
            assertFalse(svc.isGowaReady());
        } finally {
            svc.shutdown();
            server.stop(0);
        }
    }

    private static Path writeSampleAccounts(Path dir) throws IOException {
        Path file = dir.resolve("accounts.json");
        Files.writeString(file, """
                {
                  "accounts": [
                    { "name": "Caregiver1", "phone": "447000000001" },
                    { "name": "Caregiver2", "phone": "+44 7000 000002" }
                  ]
                }
                """, StandardCharsets.UTF_8);
        return file;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
