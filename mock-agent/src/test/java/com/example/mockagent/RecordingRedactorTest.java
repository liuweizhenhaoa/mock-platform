package com.example.mockagent;

import com.example.mockagent.record.Redactor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingRedactorTest {

    @Test
    void masksCredentialHeadersAndKeepsHarmlessOnes() {
        Map<String, List<String>> masked = Redactor.headers(Map.of(
                "Authorization", List.of("Bearer abc"),
                "Cookie", List.of("sid=1"),
                "Set-Cookie", List.of("sid=1; HttpOnly"),
                "X-Api-Key", List.of("k-1"),
                "Accept", List.of("application/json")));

        assertEquals(List.of("***"), masked.get("Authorization"));
        assertEquals(List.of("***"), masked.get("Cookie"));
        assertEquals(List.of("***"), masked.get("Set-Cookie"));
        assertEquals(List.of("***"), masked.get("X-Api-Key"));
        assertEquals(List.of("application/json"), masked.get("Accept"));
    }

    @Test
    void masksNestedJsonSecretsOnly() {
        String body = "{\"username\":\"alice\",\"password\":\"p@ss\",\"nested\":{"
                + "\"accessToken\":\"tok\",\"amount\":42},\"items\":[{\"client_secret\":\"s\"}]}";

        String masked = Redactor.body(body, "application/json");

        assertTrue(masked.contains("\"username\":\"alice\""));
        assertTrue(masked.contains("\"amount\":42"));
        assertTrue(masked.contains("\"password\":\"***\""));
        assertTrue(masked.contains("\"accessToken\":\"***\""));
        assertTrue(masked.contains("\"client_secret\":\"***\""));
        assertFalse(masked.contains("p@ss"));
        assertFalse(masked.contains("tok"));
    }

    @Test
    void masksFormAndQuerySecrets() {
        assertEquals("username=a&password=***&token=***",
                Redactor.body("username=a&password=p&token=t", "application/x-www-form-urlencoded"));
        assertEquals("a=1&access_token=***&b=2",
                Redactor.query("a=1&access_token=secret&b=2"));
        assertEquals("a=1", Redactor.query("a=1"));
    }

    @Test
    void enabledRecordOptionsAreParsedAndDefaultsStayOff() {
        AgentConfig defaults = AgentConfig.parse("", Map.of());
        assertFalse(defaults.isRecordEnabled());
        assertEquals(256 * 1024, defaults.getRecordMaxBodyBytes());
        assertEquals(200, defaults.getRecordMaxEntries());

        AgentConfig configured = AgentConfig.parse(
                "recordEnabled=true,recordMaxBodyBytes=1024,recordMaxEntries=5", Map.of());
        assertTrue(configured.isRecordEnabled());
        assertEquals(1024, configured.getRecordMaxBodyBytes());
        assertEquals(5, configured.getRecordMaxEntries());
    }
}
