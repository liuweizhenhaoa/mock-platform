package com.example.mockplatform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Slf4j
@Component
public class WebhookNotifier {

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onActivity(WebhookEvent event) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(event.webhookUrl()))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(event.payload()))
                    .build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .exceptionally(error -> {
                        log.warn("Webhook delivery failed for {}: {}", event.webhookUrl(),
                                error.getMessage());
                        return null;
                    });
        } catch (RuntimeException e) {
            log.warn("Invalid webhook URL {}: {}", event.webhookUrl(), e.getMessage());
        }
    }
}
