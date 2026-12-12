Refactor the WhatsApp CLI codebase to resolve session key desynchronization, WebSocket frame races, hanging futures, and potential NPEs across WhatsAppClient.java, WhatsAppOrchestrator.java, and AccountManager.java.
**1. Refactor WhatsAppClient.java**
 * **Fix Frame Race Condition:** Remove api.changePresence(true) from sendMessage(). Set presence once on authentication inside addLoggedInListener:
   ```java
   .addLoggedInListener(a -> {
       System.out.println("[Client] Session authenticated.");
       api.changePresence(Presence.AVAILABLE);
       loginFuture.complete(null);
   })
   
   ```
 * **Persist Key Ratchets on Shutdown:** Update disconnect() to serialize session state prior to closing the socket stream:
   ```java
   public void disconnect() {
       if (api != null) {
           try {
               api.store().serialize();
           } catch (Exception e) {
               System.err.println("Failed to serialize session state: " + e.getMessage());
           }
           api.disconnect().join();
       }
   }
   
   ```
 * **Sanitize Phone Numbers & Handle Self-Messaging:** In sendMessage(), strip non-digit characters and route to toUserJid() if sending to the logged-in user:
   ```java
   String cleanPhone = phone.replaceAll("\\D", "");
   Jid recipient = Jid.of(cleanPhone + "@s.whatsapp.net");
   if (api.store().jid().isPresent() && api.store().jid().get().user().equals(cleanPhone)) {
       recipient = api.store().jid().get().toUserJid();
   }
   return api.sendMessage(recipient, text);
   
   ```
 * **Prevent Unhandled Future Timeout:** In createErrorHandler(), fail loginFuture explicitly if a login error occurs:
   ```java
   if (location == ErrorHandler.Location.LOGIN && !loginFuture.isDone()) {
       loginFuture.completeExceptionally(err != null ? err : new RuntimeException("Login failed"));
   }
   
   ```
 * **Signature Cleanup:** Remove the unused String phone parameter from public void start(WebOptionsBuilder options).
**2. Refactor WhatsAppOrchestrator.java**
 * Update startService() to call client.start(options) without passing accounts.get(0).phone().
**3. Refactor AccountManager.java**
 * Guard against missing JSON properties in load() using defensive path extraction:
   ```java
   for (JsonNode node : accountsNode) {
       String name = node.path("name").asText("");
       String phone = node.path("phone").asText("");
       if (!name.isBlank() && !phone.isBlank()) {
           accounts.add(new Account(name, phone));
       }
   }
   
   ```
