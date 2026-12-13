package com.whatsapp.service;

import java.util.Scanner;

public class WhatsAppCLI {
    public static void main(String[] args) {
        String gowaUrl = resolveConfig(args, "--url=", "GOWA_URL", WhatsAppClient.DEFAULT_BASE_URL);
        String deviceId = resolveConfig(args, "--device-id=", "GOWA_DEVICE_ID", null);
        String basicAuth = resolveConfig(args, "--auth=", "GOWA_AUTH", null);

        AccountManager accountManager = new AccountManager();
        WhatsAppClient client = new WhatsAppClient(gowaUrl, deviceId, basicAuth);
        WhatsAppOrchestrator orchestrator = new WhatsAppOrchestrator(client, accountManager);

        try {
            try (var is = WhatsAppCLI.class.getClassLoader().getResourceAsStream("accounts.json")) {
                accountManager.load(is);
            }

            orchestrator.startService();

            Scanner scanner = new Scanner(System.in);
            while (true) {
                var accounts = accountManager.getAccounts();
                WhatsAppClient.ConnectionStatus status = client.checkStatus();
                System.out.println("\n--- WhatsApp CLI (GOWA: " + gowaUrl + ") ---");
                System.out.println("Status: " + formatStatus(status));
                for (int i = 0; i < accounts.size(); i++) {
                    System.out.printf("%d. %s (%s)%n", i + 1, accounts.get(i).name(), accounts.get(i).phone());
                }
                System.out.println("R. Refresh status");
                System.out.println("X. Exit");
                System.out.print("Choice: ");

                if (!scanner.hasNextLine()) {
                    break;
                }
                String choice = scanner.nextLine().trim();
                if (choice.equalsIgnoreCase("X")) {
                    break;
                }
                if (choice.equalsIgnoreCase("R") || choice.isEmpty()) {
                    continue;
                }

                try {
                    int selection = Integer.parseInt(choice) - 1;
                    System.out.print("Message: ");
                    if (!scanner.hasNextLine()) {
                        break;
                    }
                    String message = scanner.nextLine();
                    orchestrator.send(selection, message);
                } catch (NumberFormatException e) {
                    System.err.println("Invalid choice: " + choice);
                } catch (Exception e) {
                    System.err.println("Error: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("FATAL ERROR: " + e.getMessage());
        } finally {
            orchestrator.stop();
        }
    }

    private static String formatStatus(WhatsAppClient.ConnectionStatus status) {
        if (!status.reachable()) {
            return "GOWA UNREACHABLE (" + status.detail() + ")";
        }
        if (status.isReady()) {
            return "CONNECTED" + (status.jid() != null ? " (" + status.jid() + ")" : "");
        }
        return "NOT LOGGED IN (" + status.detail() + ")";
    }

    private static String resolveConfig(String[] args, String prefix, String envKey, String defaultValue) {
        if (args != null) {
            for (String arg : args) {
                if (arg != null && arg.startsWith(prefix)) {
                    return arg.substring(prefix.length());
                }
            }
        }
        String envVal = System.getenv(envKey);
        if (envVal != null && !envVal.isBlank()) {
            return envVal;
        }
        return defaultValue;
    }
}
