package com.example.mockplatform.service;

import com.example.mockplatform.dto.BatchConditionsRequest;
import com.example.mockplatform.dto.BatchResponseRequest;
import com.example.mockplatform.dto.BatchUndoRequest;
import com.example.mockplatform.dto.BatchUpdateResult;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.BatchUndoLedgerRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 批量回滚台账持久化（backlog #9 / R12）：改前快照落 mock_batch_undo_ledger、与批量改动同事务
 * 提交，「重启」（全新服务实例，进程内不再有任何台账状态）后仍可预览并回滚；台账整体只保留
 * 最近 20 批，回滚消耗后行即删除。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:batch-undo-ledger;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class BatchUndoLedgerPersistenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private HttpRuleBatchService batchService;
    @Autowired
    private HttpRuleService ruleService;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;
    @Autowired
    private BatchUndoLedgerRepository ledgerRepository;
    @Autowired
    private JsonSupport jsonSupport;
    @Autowired
    private PlatformTransactionManager transactionManager;

    /** 模拟服务重启：台账必须完全来自库表，而不是构造它的进程。 */
    private HttpRuleBatchService restarted() {
        return new HttpRuleBatchService(ruleService, ruleRepository, ledgerRepository,
                projectService, jsonSupport, transactionManager);
    }

    @Test
    void responseLedgerSurvivesRestartAndRestoresFaultRoundTrip() throws Exception {
        Project project = project("LEDGERS");
        Environment dev = environment(project, "dev");
        HttpMockRule a = ruleService.create(project.getId(),
                rule("ledger a", "/api/ledger-a", dev.getId(), 200, "{\"a\":1}",
                        new FaultInjection("timeout", 2000)));
        HttpMockRule b = ruleService.create(project.getId(),
                rule("ledger b", "/api/ledger-b", dev.getId(), 201, "{\"b\":2}", null));

        BatchUpdateResult applied = batchService.updateResponse(project.getId(),
                new BatchResponseRequest(List.of(a.getId(), b.getId()), 503, "application/json",
                        "{\"down\":true}", null, null, new FaultInjection("reset", null),
                        false, null));
        String batchId = applied.undoBatchId();
        assertThat(batchId).isNotBlank();
        assertThat(ledgerRepository.findByBatchId(batchId)).isPresent();
        // 快照里存的是改前值，序列化保真（嵌套 faultInjection 也要能原样读回）。
        JsonNode payload = JSON.readTree(ledgerRepository.findByBatchId(batchId).orElseThrow().getPayload());
        assertThat(payload.get(String.valueOf(a.getId())).get("statusCode").asInt()).isEqualTo(200);
        assertThat(payload.get(String.valueOf(a.getId())).get("faultInjection").get("mode").asText())
                .isEqualTo("timeout");

        HttpMockRule reloadedA = ruleRepository.findById(a.getId()).orElseThrow();
        assertThat(reloadedA.getStatusCode()).isEqualTo(503);

        var preview = restarted().undoPreview(project.getId(), batchId);
        assertThat(preview.restorable()).isEqualTo(2);
        var undone = restarted().undo(project.getId(), new BatchUndoRequest(batchId));
        assertThat(undone.affected()).isEqualTo(2);

        HttpMockRule restoredA = ruleRepository.findById(a.getId()).orElseThrow();
        HttpMockRule restoredB = ruleRepository.findById(b.getId()).orElseThrow();
        assertThat(restoredA.getStatusCode()).isEqualTo(200);
        assertThat(restoredA.getResponseBody()).isEqualTo("{\"a\":1}");
        assertThat(restoredA.getFaultInjection()).isEqualTo(new FaultInjection("timeout", 2000));
        assertThat(restoredB.getStatusCode()).isEqualTo(201);
        assertThat(restoredB.getFaultInjection()).isNull();

        // 消耗即删行；重复回滚按「不存在或已过期」拒绝。
        assertThat(ledgerRepository.findByBatchId(batchId)).isEmpty();
        assertThatThrownBy(() -> restarted().undo(project.getId(), new BatchUndoRequest(batchId)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("回滚批次不存在或已过期");
    }

    @Test
    void ledgerKeepsOnlyTheNewestTwentyBatchesAcrossProjects() {
        Project one = project("LEDGTRIM");
        Environment dev = environment(one, "dev");
        HttpMockRule rule = ruleService.create(one.getId(),
                rule("trim", "/api/trim", dev.getId(), 200, "{\"t\":1}", null));
        Project two = project("LEDGTRIM2");
        Environment dev2 = environment(two, "dev");
        HttpMockRule other = ruleService.create(two.getId(),
                rule("trim other", "/api/trim2", dev2.getId(), 200, "{\"t\":2}", null));

        List<String> batchIds = new java.util.ArrayList<>();
        for (int i = 0; i < 23; i++) {
            Long target = i % 2 == 0 ? rule.getId() : other.getId();
            Long projectId = i % 2 == 0 ? one.getId() : two.getId();
            batchIds.add(batchService.updateResponse(projectId, new BatchResponseRequest(
                    List.of(target), 400 + i, "application/json", "{\"round\":" + i + "}",
                    null, null, null, false, null)).undoBatchId());
        }

        assertThat(ledgerRepository.count()).isEqualTo(20);
        // 最旧的 3 批被淘汰，最近 20 批仍在，且新实例可回滚最新一批。
        for (String evicted : batchIds.subList(0, 3)) {
            assertThat(ledgerRepository.findByBatchId(evicted)).isEmpty();
        }
        assertThat(ledgerRepository.findByBatchId(batchIds.get(22))).isPresent();
        var undone = restarted().undo(one.getId(), new BatchUndoRequest(batchIds.get(22)));
        assertThat(undone.affected()).isEqualTo(1);
        // 第 22 批把规则改成 422，它的改前快照来自第 20 批（420），回滚应还原到 420。
        assertThat(ruleRepository.findById(rule.getId()).orElseThrow().getStatusCode()).isEqualTo(420);
        assertThatThrownBy(() -> restarted().undo(one.getId(), new BatchUndoRequest(batchIds.get(0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("回滚批次不存在或已过期");
    }

    @Test
    void conditionsLedgerRestoresOnlyTheAddedConditionAfterRestart() throws Exception {
        Project project = project("LEDGCC");
        Environment dev = environment(project, "dev");
        MatchCondition base = new MatchCondition("HEADER", "X-Base", "equals", TextNode.valueOf("1"));
        HttpMockRule rule = ruleService.create(project.getId(),
                new HttpRuleRequest("ledger c", "/api/ledger-c", "GET", null, null, "NONE", null,
                        200, "application/json", "{\"ok\":true}", null, 0, 0, true,
                        dev.getId(), null, true, null, null, null, null, List.of(base), null));

        String batchId = batchService.updateConditions(project.getId(), new BatchConditionsRequest(
                List.of(rule.getId()),
                List.of(new MatchCondition("HEADER", "X-Case", "equals", TextNode.valueOf("v1"))),
                false, null)).undoBatchId();

        var preview = restarted().undoPreview(project.getId(), batchId);
        assertThat(preview.scope()).isEqualTo("CONDITIONS");
        assertThat(preview.restorable()).isEqualTo(1);
        assertThat(preview.rows().get(0).beforeSummary()).contains("1 个条件");
        assertThat(preview.rows().get(0).currentSummary()).contains("2 个条件");

        restarted().undo(project.getId(), new BatchUndoRequest(batchId));
        JsonNode restored = JSON.readTree(
                ruleRepository.findById(rule.getId()).orElseThrow().getMatchConditions());
        assertThat(restored).hasSize(1);
        assertThat(restored.get(0).get("field").asText()).isEqualTo("X-Base");
    }

    // ------------------------------------------------------------------ helpers

    private Project project(String prefix) {
        return projectService.create(new ProjectRequest(prefix + System.nanoTime(), prefix, null));
    }

    private Environment environment(Project project, String code) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, false));
    }

    private HttpRuleRequest rule(String name, String path, Long envId, int statusCode, String body,
                                 FaultInjection fault) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null,
                statusCode, "application/json", body, null, 0, 0, true,
                envId, null, true, null, null, null, null, null, fault);
    }
}
