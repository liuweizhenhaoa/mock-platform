package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.HttpScenario;
import com.example.mockplatform.entity.ScenarioSession;
import com.example.mockplatform.repository.HttpScenarioRepository;
import com.example.mockplatform.repository.ScenarioSessionRepository;
import com.example.mockplatform.security.CurrentUser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ScenarioService {
    public static final String HEADER = "X-Mock-Scenario-Token";
    private static final String KEY = "[a-zA-Z0-9_-]{1,64}";

    public record Definition(@NotNull @Pattern(regexp = KEY) String code,
                             @NotBlank @Size(max = 128) String name,
                             @NotEmpty @Size(max = 100) List<@NotNull @Valid HttpRuleRequest> rules) {
    }

    public record Batch(@NotEmpty @Size(max = 50) List<@NotNull @Valid Definition> scenarios) {
    }

    public record Activation(@NotNull @Pattern(regexp = KEY) String code,
                             @Min(1) @Max(86400) int seconds) {
    }

    private final HttpScenarioRepository catalog;
    private final ScenarioSessionRepository sessions;
    private final HttpRuleService rules;
    private final ObjectMapper mapper;

    public ScenarioService(HttpScenarioRepository catalog, ScenarioSessionRepository sessions,
                           HttpRuleService rules, ObjectMapper mapper) {
        this.catalog = catalog;
        this.sessions = sessions;
        this.rules = rules;
        this.mapper = mapper;
    }

    public List<Definition> list(Environment env) {
        return catalog.findByEnvironmentIdAndActorOrderByCode(env.getId(), CurrentUser.username())
                .stream().map(row -> read(row.getDefinition())).toList();
    }

    @Transactional
    public List<String> save(Environment env, Batch batch, boolean update) {
        ProductionGuard.requireMockAllowed(env);
        Set<String> codes = new LinkedHashSet<>();
        for (Definition def : batch.scenarios()) {
            if (!codes.add(def.code())) {
                throw new IllegalArgumentException("Duplicate code: " + def.code());
            }
            String actor = CurrentUser.username();
            var existing = catalog.findByEnvironmentIdAndActorAndCode(env.getId(), actor, def.code());
            if (existing.isPresent() != update) {
                throw new ResponseStatusException(update ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT, def.code());
            }
            HttpScenario row = existing.orElseGet(HttpScenario::new);
            row.setActor(actor);
            row.setEnvironmentId(env.getId());
            row.setCode(def.code());
            Set<Map<String, Object>> conditions = new HashSet<>();
            for (HttpRuleRequest rule : def.rules()) {
                if (!conditions.add(rules.conditionsOf(prepare(env, rule)))) {
                    throw new IllegalArgumentException("Duplicate conditions in " + def.code());
                }
            }
            row.setDefinition(write(def));
            catalog.save(row);
        }
        return List.copyOf(codes);
    }

    private HttpMockRule prepare(Environment env, HttpRuleRequest rule) {
        if (!env.getId().equals(rule.environmentId()) || rule.targetHost() != null
                || rule.responseSequence() != null || Boolean.FALSE.equals(rule.enabled())
                || rule.expiresAt() != null || rule.permanent() != null) {
            throw new IllegalArgumentException("Expected active HTTP rule in selected environment with session TTL");
        }
        return rules.prepareCandidate(env.getProjectId(), rule);
    }

    private Optional<ScenarioSession> session(Environment env, String slot) {
        if (!slot.matches(KEY)) {
            throw new IllegalArgumentException("Invalid session name");
        }
        return sessions.findByEnvironmentIdAndActorAndSlot(env.getId(), CurrentUser.username(), slot);
    }

    @Transactional
    public void off(Environment env, String slot) {
        session(env, slot).ifPresent(sessions::delete);
        sessions.flush();
    }

    @Transactional
    public Map<String, Object> activate(Environment env, String slot, Activation activation) {
        ProductionGuard.requireMockAllowed(env);
        String actor = CurrentUser.username();
        HttpScenario source = catalog.findByEnvironmentIdAndActorAndCode(env.getId(), actor, activation.code())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, activation.code()));
        off(env, slot);
        ScenarioSession next = new ScenarioSession();
        next.setActor(actor);
        next.setEnvironmentId(env.getId());
        next.setSlot(slot);
        next.setToken(UUID.randomUUID().toString());
        next.setExpiresAt(Instant.now().plusSeconds(activation.seconds()));
        next.setSnapshot(source.getDefinition());
        // Normalize once per activation. Never resolve an environment for every rule on every request.
        next.setCompiledRules(write(read(next.getSnapshot()).rules().stream()
                .map(rule -> prepare(env, rule)).toList()));
        return view(sessions.save(next));
    }

    public Map<String, Object> current(Environment env, String slot) {
        return session(env, slot).filter(s -> s.getExpiresAt().isAfter(Instant.now()))
                .map(this::view).orElse(Map.of("active", false));
    }

    // Negative IDs separate temporary log entries from persistent HTTP rule IDs.
    private long ruleId(ScenarioSession session, int index) {
        return -(session.getId() * 1000) + index;
    }

    private Map<String, Object> view(ScenarioSession session) {
        Definition def = read(session.getSnapshot());
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < def.rules().size(); i++) {
            ids.add(ruleId(session, i));
        }
        return Map.of("active", true, "token", session.getToken(), "expiresAt", session.getExpiresAt(),
                "scenario", def, "ruleIds", ids, "session", session.getSlot());
    }

    public List<HttpMockRule> resolve(Environment env, String token) {
        if (!token.matches("[a-f0-9-]{36}")) {
            return List.of();
        }
        var active = sessions.findByEnvironmentIdAndToken(env.getId(), token)
                .filter(s -> token.equals(s.getToken()) && s.getExpiresAt().isAfter(Instant.now()));
        if (active.isEmpty()) {
            return List.of();
        }
        ScenarioSession session = active.get();
        try {
            HttpMockRule[] result = mapper.readValue(session.getCompiledRules(), HttpMockRule[].class);
            for (int i = 0; i < result.length; i++) {
                result[i].setId(ruleId(session, i));
                result[i].setExpiresAt(session.getExpiresAt());
            }
            return Arrays.asList(result);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read active scenario", e);
        }
    }

    private String write(Object def) {
        try {
            return mapper.writeValueAsString(def);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid scenario", e);
        }
    }

    private Definition read(String data) {
        try {
            return mapper.readValue(data, Definition.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read scenario", e);
        }
    }
}
