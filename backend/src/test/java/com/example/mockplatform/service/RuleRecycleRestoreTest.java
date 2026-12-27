package com.example.mockplatform.service;

import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回收站恢复必须字段全保留：曾经 withEnabled 走 19 参构造器，导致「已过期」的规则恢复后
 * 悄悄丢掉 matchBody / responseSequence / matchConditions / faultInjection，用户看到的是一条
 * 面目全非的裸规则。这里分别钉住过期恢复与未过期恢复两条路径。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:recycle-restore;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class RuleRecycleRestoreTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private RuleRecycleService ruleRecycleService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;
    @Autowired
    private ObjectMapper objectMapper;

    private HttpRuleRequest richRequest(Long projectId, Instant expiresAt) throws Exception {
        return new HttpRuleRequest("rich-rule", "/api/rich", "POST",
                Map.of("X-Tenant", "t1"), null, "NONE", null,
                200, "application/json", "{\"base\":true}", null,
                0, 5, true, null, expiresAt, expiresAt == null,
                null, null,
                List.of(new BodyCondition("amount", "GTE", objectMapper.readTree("\"100\""))),
                new ResponseSequence("loop", List.of(
                        new ResponseStep(200, "application/json", "{\"seq\":1}", null, 300, null),
                        new ResponseStep(201, "text/plain", "two", Map.of("X-Step", List.of("2")), 0, 3))),
                List.of(new MatchCondition("HEADER", "X-Channel", "equals",
                        objectMapper.readTree("\"blue\""))),
                new FaultInjection("timeout", 9000));
    }

    private void assertRichFields(HttpMockRule restored) throws Exception {
        assertThat(restored.getName()).isEqualTo("rich-rule");
        assertThat(restored.getResponseSequence()).isNotNull();
        assertThat(restored.getResponseSequence().mode()).isEqualTo("loop");
        assertThat(restored.getResponseSequence().steps()).hasSize(2);
        assertThat(restored.getResponseSequence().steps().get(0).delayMs()).isEqualTo(300);
        assertThat(restored.getResponseSequence().steps().get(1).weight()).isEqualTo(3);
        assertThat(restored.getResponseSequence().steps().get(1).responseHeaders())
                .containsEntry("X-Step", List.of("2"));
        assertThat(restored.getMatchConditions()).isNotBlank();
        assertThat(restored.getMatchConditions()).contains("X-Channel");
        assertThat(restored.getMatchBody()).isNotBlank();
        assertThat(restored.getMatchBody()).contains("amount");
        assertThat(restored.getFaultInjection()).isEqualTo(new FaultInjection("timeout", 9000));
    }

    @Test
    void restoringAnExpiredRuleKeepsEveryAdvancedFieldAndComesBackDisabled() throws Exception {
        Project project = projectService.create(
                new ProjectRequest("RCR6EXP" + System.nanoTime(), "recycle expired", null));
        HttpMockRule created = httpRuleService.create(project.getId(),
                richRequest(project.getId(), Instant.now().minusSeconds(60)));
        Long recycleItemId = httpRuleService.delete(created.getId());

        Map<String, Object> restoredPayload = ruleRecycleService.restore(project.getId(), recycleItemId);
        assertThat(restoredPayload.get("restoredAsDisabled")).isEqualTo(true);

        HttpMockRule restored = ruleRepository.findById(
                ((Number) restoredPayload.get("restoredRuleId")).longValue()).orElseThrow();
        assertThat(restored.isEnabled()).isFalse();
        assertRichFields(restored);
    }

    @Test
    void restoringAFutureDatedRuleKeepsEveryAdvancedFieldAndStaysEnabled() throws Exception {
        Project project = projectService.create(
                new ProjectRequest("RCR6LIVE" + System.nanoTime(), "recycle live", null));
        HttpMockRule created = httpRuleService.create(project.getId(),
                richRequest(project.getId(), Instant.now().plusSeconds(3600)));
        Long recycleItemId = httpRuleService.delete(created.getId());

        Map<String, Object> restoredPayload = ruleRecycleService.restore(project.getId(), recycleItemId);
        assertThat(restoredPayload.get("restoredAsDisabled")).isEqualTo(false);

        HttpMockRule restored = ruleRepository.findById(
                ((Number) restoredPayload.get("restoredRuleId")).longValue()).orElseThrow();
        assertThat(restored.isEnabled()).isTrue();
        assertRichFields(restored);
    }

    @Test
    void restoringAPermanentRuleKeepsSequenceAndFaultAndRoundTripsThroughRecycleAgain() throws Exception {
        Project project = projectService.create(
                new ProjectRequest("RCR6PERM" + System.nanoTime(), "recycle perm", null));
        HttpMockRule created = httpRuleService.create(project.getId(), richRequest(project.getId(), null));
        Long firstItem = httpRuleService.delete(created.getId());
        Map<String, Object> firstRestore = ruleRecycleService.restore(project.getId(), firstItem);
        HttpMockRule restored = ruleRepository.findById(
                ((Number) firstRestore.get("restoredRuleId")).longValue()).orElseThrow();
        assertRichFields(restored);

        // 恢复出来的规则再删一次，快照依旧完整（二次删除 + 二次恢复不掉字段）。
        Long secondItem = httpRuleService.delete(restored.getId());
        assertThat(secondItem).isNotNull();
        Map<String, Object> secondRestore = ruleRecycleService.restore(project.getId(), secondItem);
        HttpMockRule again = ruleRepository.findById(
                ((Number) secondRestore.get("restoredRuleId")).longValue()).orElseThrow();
        assertRichFields(again);
    }
}
