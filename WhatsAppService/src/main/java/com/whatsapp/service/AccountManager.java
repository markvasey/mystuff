package com.whatsapp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class AccountManager {
    public record Account(String name, String phone) {}

    private final List<Account> accounts = new ArrayList<>();

    public void load(InputStream inputStream) throws Exception {
        accounts.clear();
        if (inputStream == null) {
            return;
        }
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(inputStream);
        if (root == null) {
            return;
        }
        JsonNode accountsNode = root.path("accounts");
        if (accountsNode.isArray()) {
            for (JsonNode node : accountsNode) {
                String name = node.path("name").asText("").trim();
                String phone = node.path("phone").asText("").trim();
                if (!name.isBlank() && !phone.isBlank()) {
                    accounts.add(new Account(name, phone));
                }
            }
        }
    }

    public List<Account> getAccounts() {
        return List.copyOf(accounts);
    }

    public Account getAccount(int index) {
        if (index < 0 || index >= accounts.size()) {
            return null;
        }
        return accounts.get(index);
    }
}
