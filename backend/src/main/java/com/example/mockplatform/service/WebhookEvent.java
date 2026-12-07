package com.example.mockplatform.service;

/**
 * Payload published after the activity transaction commits. The listener sends it fire-and-forget
 * so a slow webhook can never slow down or roll back a rule save.
 */
public record WebhookEvent(String webhookUrl, String payload) {
}
