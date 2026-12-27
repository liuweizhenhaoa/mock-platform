package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.ProjectCloneRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 导出 / 导入包的响应序列保真：responseSequence（mode + 每步的状态码 / Content-Type / 响应体 /
 * 响应头 / delayMs / weight）必须能过「导出 -> 导入」往返逐字段一致；不含该字段的旧包照常导入
 * （按「无序列」处理，行为不变）；坏值在预检里逐条报中文错误（复用编辑器同一套上限，
 * 不允许悄悄带病入库）。项目克隆同样带上序列。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:seq-portability;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class ResponseSequencePortabilityTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private PortabilityService portabilityService;
    @Autowired
    private ObjectMapper objectMapper;

    private Project project(String prefix) {
        return projectService.create(new ProjectRequest(prefix + System.nanoTime(), prefix + " test", null));
    }

    private HttpMockRule onlyRule(Long projectId, String path) {
        List<HttpMockRule> matches = httpRuleService.list(projectId, null).stream()
                .filter(rule -> path.equals(rule.getPath())).toList();
        assertThat(matches).hasSize(1);
        return matches.get(0);
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    /** 一条带完整序列（random + 步内 delayMs / weight / 步内响应头）的规则请求。 */
    private HttpRuleRequest sequenced(String path) {
        return new HttpRuleRequest("seq-" + path, path, "GET", null, null, "NONE", null,
                200, "application/json", "{\"plain\":true}", null, 0, 1, true, null, null, true,
                null, null, null,
                new ResponseSequence("random", List.of(
                        new ResponseStep(200, "application/json", "{\"n\":1}", Map.of("X-Step", List.of("one")), 250, 5),
                        new ResponseStep(202, "text/plain", "second", null, 0, 1))));
    }

    private void assertSequenceFidelity(ResponseSequence sequence) {
        assertThat(sequence).isNotNull();
        assertThat(sequence.mode()).isEqualTo("random");
        assertThat(sequence.steps()).hasSize(2);
        assertThat(sequence.steps().get(0).statusCode()).isEqualTo(200);
        assertThat(sequence.steps().get(0).contentType()).isEqualTo("application/json");
        assertThat(sequence.steps().get(0).responseBody()).isEqualTo("{\"n\":1}");
        assertThat(sequence.steps().get(0).responseHeaders()).containsEntry("X-Step", List.of("one"));
        assertThat(sequence.steps().get(0).delayMs()).isEqualTo(250);
        assertThat(sequence.steps().get(0).weight()).isEqualTo(5);
        assertThat(sequence.steps().get(1).statusCode()).isEqualTo(202);
        assertThat(sequence.steps().get(1).contentType()).isEqualTo("text/plain");
        assertThat(sequence.steps().get(1).responseBody()).isEqualTo("second");
        assertThat(sequence.steps().get(1).delayMs()).isEqualTo(0);
        assertThat(sequence.steps().get(1).weight()).isEqualTo(1);
    }

    @Test
    void exportCarriesEverySequenceFieldAndReimportRestoresThemExactly() throws Exception {
        Project source = project("SEQRT");
        httpRuleService.create(source.getId(), sequenced("/keep"));

        ExportBundle bundle = portabilityService.export(source.getId());
        ExportBundle.HttpRuleData exported = bundle.project().httpRules().get(0);
        assertSequenceFidelity(exported.responseSequence());

        byte[] rewritten = objectMapper.writeValueAsBytes(new ExportBundle(bundle.schemaVersion(),
                bundle.exportedAt(), bundle.platformVersion(), new ExportBundle.ProjectData(
                source.getCode() + System.nanoTime(), bundle.project().name(),
                bundle.project().description(), bundle.project().environments(),
                bundle.project().httpRules(), bundle.project().methodRules(), bundle.project().mqTopics())));
        authenticateAsAdmin();
        ImportResult result = portabilityService.execute(rewritten, "copy");

        HttpMockRule imported = onlyRule(result.projectId(), "/keep");
        assertSequenceFidelity(imported.getResponseSequence());
        // 序列之外的普通字段照旧：单响应体仍是导出前那份
        assertThat(imported.getResponseBody()).isEqualTo("{\"plain\":true}");

        // 再导出一次（导入产物可继续被导出，链路稳定）
        assertSequenceFidelity(portabilityService.export(result.projectId())
                .project().httpRules().get(0).responseSequence());
    }

    @Test
    void legacyPackWithoutTheFieldStillImportsAsNoSequence() throws Exception {
        Project source = project("SEQOLD");
        httpRuleService.create(source.getId(), sequenced("/old"));

        ObjectNode node = objectMapper.convertValue(portabilityService.export(source.getId()), ObjectNode.class);
        for (JsonNode rule : node.path("project").path("httpRules")) {
            ((ObjectNode) rule).remove("responseSequence");
        }
        ((ObjectNode) node.path("project")).put("code", source.getCode() + System.nanoTime());

        authenticateAsAdmin();
        ImportResult result = portabilityService.execute(objectMapper.writeValueAsBytes(node), "copy");
        HttpMockRule imported = onlyRule(result.projectId(), "/old");
        assertThat(imported.getResponseSequence()).isNull();
        assertThat(imported.getResponseBody()).isEqualTo("{\"plain\":true}");
    }

    @Test
    void brokenSequenceFailsPreviewWithReadableChineseErrors() throws Exception {
        Project source = project("SEQBAD");
        httpRuleService.create(source.getId(), sequenced("/bad"));
        ObjectNode node = objectMapper.convertValue(portabilityService.export(source.getId()), ObjectNode.class);
        ((ObjectNode) node.path("project").path("httpRules").get(0)).put("responseSequence", "不是对象");

        assertThatThrownBy(() -> portabilityService.dryRun(objectMapper.writeValueAsBytes(node)))
                .isInstanceOfSatisfying(ImportException.class, e -> assertThat(e.getErrors())
                        .anySatisfy(error -> assertThat(error.message()).contains("必须是对象")));
    }

    @Test
    void oversizeSequenceIsRejectedByLimitsNotSilentlyTruncated() throws Exception {
        Project source = project("SEQOVER");
        httpRuleService.create(source.getId(), sequenced("/over"));
        ObjectNode node = objectMapper.convertValue(portabilityService.export(source.getId()), ObjectNode.class);
        var steps = ((ObjectNode) node.path("project").path("httpRules").get(0))
                .putObject("responseSequence").put("mode", "last").putArray("steps");
        for (int i = 0; i < ResponseSequenceSupport.MAX_STEPS + 1; i++) {
            steps.addObject().put("responseBody", "s" + i);
        }

        assertThatThrownBy(() -> portabilityService.dryRun(objectMapper.writeValueAsBytes(node)))
                .isInstanceOfSatisfying(ImportException.class, e -> assertThat(e.getErrors())
                        .anySatisfy(error -> assertThat(error.message()).contains("最多 20 步")));
    }

    @Test
    void cloneProjectKeepsTheSequence() {
        Project source = project("SEQCLONE");
        httpRuleService.create(source.getId(), sequenced("/clone-me"));

        ImportResult cloned = portabilityService.cloneProject(source.getId(),
                new ProjectCloneRequest(null, null));
        assertSequenceFidelity(onlyRule(cloned.projectId(), "/clone-me").getResponseSequence());
    }
}
