package com.markvasey.networkexplorer.service;

import java.util.Optional;

/**
 * Abstraction over the OS credential keyring (GNOME Keyring / FreeDesktop Secret Service)
 * so router admin passwords are stored encrypted at rest and never persisted in SQLite.
 */
public interface KeyringCredentialStore {

    boolean isAvailable();

    void storeRouterPassword(String routerIp, String password);

    Optional<String> retrieveRouterPassword(String routerIp);

    boolean hasRouterPassword(String routerIp);

    void deleteRouterPassword(String routerIp);
}
