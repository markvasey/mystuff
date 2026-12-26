package com.markvasey.networkexplorer.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Stores and retrieves router credentials via Linux FreeDesktop Secret Service
 * (GNOME Keyring) using python3-secretstorage over the user's D-Bus session.
 * Secrets are piped exclusively via stdin/stdout—never passed on the command line
 * and never written to disk or SQLite.
 */
@Service
public class LinuxSecretServiceKeyringStore implements KeyringCredentialStore {

    private static final String PYTHON_BIN = "/usr/bin/python3";

    private static final String KEYRING_SCRIPT = """
            import sys, secretstorage
            action = sys.argv[1]
            host = sys.argv[2] if len(sys.argv) > 2 else ""
            conn = secretstorage.dbus_init()
            col = secretstorage.get_default_collection(conn)
            if action == "ping":
                sys.stdout.write("OK")
                sys.exit(0)
            attrs = {"application": "NetworkExplorer", "service": "linksys-jnap", "host": host}
            if action == "has":
                items = list(col.search_items(attrs))
                sys.stdout.write("1" if items else "0")
            elif action == "get":
                if col.is_locked():
                    col.unlock()
                items = list(col.search_items(attrs))
                if not items:
                    sys.exit(2)
                item = items[0]
                if item.is_locked():
                    item.unlock()
                sys.stdout.buffer.write(item.get_secret())
            elif action == "set":
                secret = sys.stdin.buffer.read()
                if col.is_locked():
                    col.unlock()
                label = f"NetworkExplorer Linksys Router ({host})"
                col.create_item(label, attrs, secret, replace=True)
            elif action == "delete":
                if col.is_locked():
                    col.unlock()
                for item in list(col.search_items(attrs)):
                    item.delete()
            """;

    @Override
    public boolean isAvailable() {
        if (!Files.isExecutable(Path.of(PYTHON_BIN))) {
            return false;
        }
        try {
            KeyringResult res = runHelper("ping", "127.0.0.1", null);
            return res.exitCode == 0 && "OK".equals(res.stdout.trim());
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void storeRouterPassword(String routerIp, String password) {
        validateRouterIp(routerIp);
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Router password must not be empty");
        }
        KeyringResult res = runHelper("set", routerIp.trim(), password);
        if (res.exitCode != 0) {
            throw new IllegalStateException("Failed to store router password in Linux Keyring: " + res.stderr);
        }
    }

    @Override
    public Optional<String> retrieveRouterPassword(String routerIp) {
        validateRouterIp(routerIp);
        KeyringResult res = runHelper("get", routerIp.trim(), null);
        if (res.exitCode == 2) {
            return Optional.empty();
        }
        if (res.exitCode != 0) {
            return Optional.empty();
        }
        return res.stdout.isEmpty() ? Optional.empty() : Optional.of(res.stdout);
    }

    @Override
    public boolean hasRouterPassword(String routerIp) {
        if (!ScanSafetyPolicy.isPrivateLanIpv4(routerIp)) {
            return false;
        }
        try {
            KeyringResult res = runHelper("has", routerIp.trim(), null);
            return res.exitCode == 0 && "1".equals(res.stdout.trim());
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void deleteRouterPassword(String routerIp) {
        validateRouterIp(routerIp);
        runHelper("delete", routerIp.trim(), null);
    }

    private static void validateRouterIp(String routerIp) {
        if (!ScanSafetyPolicy.isPrivateLanIpv4(routerIp)) {
            throw new IllegalArgumentException("Router IP must be a valid private LAN IPv4 address");
        }
    }

    private KeyringResult runHelper(String action, String host, String stdinSecret) {
        ProcessBuilder pb = new ProcessBuilder(List.of(PYTHON_BIN, "-c", KEYRING_SCRIPT, action, host));
        ensureDbusSessionAddress(pb.environment());
        try {
            Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) {
                if (stdinSecret != null) {
                    os.write(stdinSecret.getBytes(StandardCharsets.UTF_8));
                }
            }
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new KeyringResult(-1, "", "Timed out accessing Linux Keyring");
            }
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return new KeyringResult(p.exitValue(), stdout, stderr.trim());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new KeyringResult(-1, "", e.getMessage());
        } catch (IOException e) {
            return new KeyringResult(-1, "", e.getMessage());
        }
    }

    private static void ensureDbusSessionAddress(Map<String, String> env) {
        String existing = env.get("DBUS_SESSION_BUS_ADDRESS");
        if (existing != null && !existing.isBlank()) {
            return;
        }
        resolveCurrentUid().ifPresent(uid -> {
            Path bus = Path.of("/run/user/" + uid + "/bus");
            if (Files.exists(bus)) {
                env.put("DBUS_SESSION_BUS_ADDRESS", "unix:path=" + bus);
            }
        });
    }

    private static Optional<String> resolveCurrentUid() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.UTF_8)) {
                if (line.startsWith("Uid:")) {
                    String[] parts = line.split("\\s+");
                    if (parts.length >= 2) {
                        return Optional.of(parts[1].trim());
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return Optional.empty();
    }

    private record KeyringResult(int exitCode, String stdout, String stderr) {
    }
}
