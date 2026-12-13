package com.whatsapp.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class WhatsAppOrchestratorTest {

    @Mock
    private WhatsAppClient mockClient;

    @Mock
    private AccountManager mockAccountManager;

    private WhatsAppOrchestrator orchestrator;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        orchestrator = new WhatsAppOrchestrator(mockClient, mockAccountManager, Duration.ofMillis(10));
        when(mockClient.getBaseUrl()).thenReturn("http://localhost:3000");
    }

    @Test
    public void testStartServiceReadyImmediately() throws Exception {
        when(mockAccountManager.getAccounts()).thenReturn(List.of(
                new AccountManager.Account("Test", "12345")
        ));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(true, true, true, "dev-1", "447557986809@s.whatsapp.net", "Connected")
        );

        orchestrator.startService(Duration.ofSeconds(1));

        verify(mockClient, times(1)).checkStatus();
    }

    @Test
    public void testStartServiceFailsFastWhenGowaUnreachable() {
        when(mockAccountManager.getAccounts()).thenReturn(List.of(
                new AccountManager.Account("Test", "12345")
        ));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(false, false, false, null, null, "Connection refused")
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> orchestrator.startService(Duration.ofSeconds(1)));
        assertTrue(ex.getMessage().contains("not reachable"));
    }

    @Test
    public void testStartServiceWaitsUntilLoggedIn() throws Exception {
        when(mockAccountManager.getAccounts()).thenReturn(List.of(
                new AccountManager.Account("Test", "12345")
        ));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(true, true, false, null, null, "Not logged in"),
                new WhatsAppClient.ConnectionStatus(true, true, true, "dev-1", "447557986809@s.whatsapp.net", "Connected")
        );

        orchestrator.startService(Duration.ofSeconds(2));

        verify(mockClient, times(2)).checkStatus();
    }

    @Test
    public void testStartServiceTimesOutIfNeverLoggedIn() {
        when(mockAccountManager.getAccounts()).thenReturn(List.of(
                new AccountManager.Account("Test", "12345")
        ));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(true, true, false, null, null, "Waiting for QR scan")
        );

        assertThrows(TimeoutException.class, () -> orchestrator.startService(Duration.ofMillis(40)));
    }

    @Test
    public void testSendSucceedsWhenConnected() throws Exception {
        when(mockAccountManager.getAccount(0)).thenReturn(new AccountManager.Account("Mark", "447557986809"));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(true, true, true, "dev-1", "447557986809@s.whatsapp.net", "Connected")
        );
        when(mockClient.sendMessage("447557986809", "Hi"))
                .thenReturn(new WhatsAppClient.SendResult("MSG-1", "SENT", "Success"));

        WhatsAppClient.SendResult result = orchestrator.send(0, "Hi");

        assertEquals("MSG-1", result.messageId());
        verify(mockClient).sendMessage("447557986809", "Hi");
    }

    @Test
    public void testSendFailsWhenNotConnected() {
        when(mockAccountManager.getAccount(0)).thenReturn(new AccountManager.Account("Mark", "447557986809"));
        when(mockClient.checkStatus()).thenReturn(
                new WhatsAppClient.ConnectionStatus(true, false, false, null, null, "Disconnected")
        );

        assertThrows(IllegalStateException.class, () -> orchestrator.send(0, "Hi"));
    }

    @Test
    public void testSendRejectsInvalidIndex() {
        when(mockAccountManager.getAccount(99)).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> orchestrator.send(99, "Hi"));
    }
}
