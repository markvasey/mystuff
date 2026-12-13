package com.whatsapp.service;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

public class WhatsAppOrchestrator {
    private static final Duration DEFAULT_LOGIN_WAIT = Duration.ofMinutes(3);
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(2);

    private final WhatsAppClient client;
    private final AccountManager accountManager;
    private final Duration pollInterval;

    public WhatsAppOrchestrator(WhatsAppClient client, AccountManager accountManager) {
        this(client, accountManager, DEFAULT_POLL_INTERVAL);
    }

    WhatsAppOrchestrator(WhatsAppClient client, AccountManager accountManager, Duration pollInterval) {
        this.client = client;
        this.accountManager = accountManager;
        this.pollInterval = pollInterval;
    }

    public void startService() throws Exception {
        startService(DEFAULT_LOGIN_WAIT);
    }

    public void startService(Duration loginWaitTimeout) throws Exception {
        var accounts = accountManager.getAccounts();
        if (accounts.isEmpty()) {
            throw new IllegalStateException("No accounts available in accounts.json");
        }

        WhatsAppClient.ConnectionStatus status = client.checkStatus();
        if (!status.reachable()) {
            throw new IllegalStateException(
                    "GOWA server is not reachable at " + client.getBaseUrl()
                            + ". Start it first with ./start-gowa.sh"
            );
        }

        if (!status.isReady()) {
            System.out.println("[Orchestrator] GOWA is running at " + client.getBaseUrl()
                    + " but WhatsApp is not logged in yet.");
            System.out.println("[Orchestrator] Open " + client.getBaseUrl()
                    + " in your browser and scan the QR code (waiting up to "
                    + loginWaitTimeout.toSeconds() + "s)...");

            long deadlineNanos = System.nanoTime() + loginWaitTimeout.toNanos();
            while (!status.isReady()) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw new TimeoutException(
                            "Timed out waiting for WhatsApp login in GOWA (" + client.getBaseUrl() + "). "
                                    + "Last status: " + status.detail()
                    );
                }
                Thread.sleep(pollInterval.toMillis());
                status = client.checkStatus();
                if (!status.reachable()) {
                    throw new IllegalStateException("Lost connection to GOWA server at " + client.getBaseUrl());
                }
            }
        }

        System.out.println("[Orchestrator] Service Ready. Connected via GOWA"
                + (status.jid() != null ? " as " + status.jid() : "")
                + (status.deviceId() != null ? " (device=" + status.deviceId() + ")" : ""));
    }

    public WhatsAppClient.SendResult send(int accountIndex, String message) throws Exception {
        var account = accountManager.getAccount(accountIndex);
        if (account == null) {
            throw new IllegalArgumentException("Invalid account index");
        }

        WhatsAppClient.ConnectionStatus status = client.checkStatus();
        if (!status.isReady()) {
            throw new IllegalStateException("WhatsApp is not connected: " + status.detail());
        }

        WhatsAppClient.SendResult result = client.sendMessage(account.phone(), message);
        String idDisplay = (result.messageId() != null && !result.messageId().isBlank())
                ? result.messageId()
                : "acknowledged";
        System.out.println(">>> Sent to " + account.name() + ": " + idDisplay + " (" + result.status() + ")");
        return result;
    }

    public void stop() {
        // GOWA runs as an independent persistent daemon so sessions stay alive across CLI runs.
    }
}
