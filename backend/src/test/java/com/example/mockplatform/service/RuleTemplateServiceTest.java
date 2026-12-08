package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.RuleTemplateBundle;
import com.example.mockplatform.dto.RuleTemplateImportPreview;
import com.example.mockplatform.dto.RuleTemplateImportResult;
import com.example.mockplatform.dto.RuleTemplateRequest;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RuleTemplate;
import com.example.mockplatform.entity.RuleTemplateVersion;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mocktest;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class RuleTemplateServiceTest {

    private static final String HTTP_PAYLOAD = """
            {"name":"订单查询","path":"/orders/{id}","method":"GET","statusCode":200,
             "contentType":"application/json","responseBody":"{\\"id\\":1}"}
            """;
    private static final String METHOD_PAYLOAD = """
            {"className":"com.example.OrderService","methodName":"find",
             "argMatchType":"NONE","returnJson":"{\\"ok\\":true}","priority":0}
            """;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private RuleTemplateService templateService;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void createAndUpdateKeepImmutableVersionHistory() {
        Project project = project("TPLVER");
        RuleTemplate created = templateService.create(project.getId(),
                new RuleTemplateRequest("订单模板", "HTTP", HTTP_PAYLOAD));

        List<RuleTemplateVersion> afterCreate = templateService.versions(project.getId(), created.getId());
        assertThat(afterCreate).hasSize(1);
        assertThat(afterCreate.get(0).getVersionNumber()).isEqualTo(1);
        assertThat(afterCreate.get(0).getSummary()).isEqualTo("创建模板");

        String updatedPayload = HTTP_PAYLOAD.replace("\\\"id\\\":1", "\\\"id\\\":2");
        templateService.update(project.getId(), created.getId(),
                new RuleTemplateRequest("订单模板 v2", "HTTP", updatedPayload));

        List<RuleTemplateVersion> afterUpdate = templateService.versions(project.getId(), created.getId());
        assertThat(afterUpdate).hasSize(2);
        assertThat(afterUpdate.get(0).getVersionNumber()).isEqualTo(2);
        assertThat(afterUpdate.get(0).getSummary()).isEqualTo("更新模板");
        assertThat(afterUpdate.get(0).getName()).isEqualTo("订单模板 v2");
        assertThat(afterUpdate.get(0).getPayload()).contains("\\\"id\\\":2");
        assertThat(afterUpdate.get(1).getPayload()).contains("\\\"id\\\":1");
    }

    @Test
    void templateNamesAreUniquePerTypeNotPerProject() {
        Project project = project("TPLNAME");
        templateService.create(project.getId(), new RuleTemplateRequest("同名", "HTTP", HTTP_PAYLOAD));

        assertThatThrownBy(() -> templateService.create(project.getId(),
                new RuleTemplateRequest("同名", "HTTP", HTTP_PAYLOAD)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已存在");

        RuleTemplate method = templateService.create(project.getId(),
                new RuleTemplateRequest("同名", "METHOD", METHOD_PAYLOAD));
        assertThat(method.getResourceType()).isEqualTo("METHOD");
    }

    @Test
    void brokenPayloadsNeverReachTheTemplateList() {
        Project project = project("TPLBAD");
        assertThatThrownBy(() -> templateService.create(project.getId(),
                new RuleTemplateRequest("缺字段", "HTTP", "{\"method\":\"GET\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path");
        assertThatThrownBy(() -> templateService.create(project.getId(),
                new RuleTemplateRequest("坏 JSON", "HTTP", "{not-json")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON");
        assertThat(templateService.list(project.getId())).isEmpty();
    }

    @Test
    void exportImportSupportsMergeAndCopyWithoutDeletingLocalTemplates() throws Exception {
        Project project = project("TPLIMPORT");
        RuleTemplate existing = templateService.create(project.getId(),
                new RuleTemplateRequest("订单模板", "HTTP", HTTP_PAYLOAD));
        templateService.create(project.getId(),
                new RuleTemplateRequest("本地独有", "HTTP", HTTP_PAYLOAD));

        RuleTemplateBundle bundle = templateService.export(project.getId());
        assertThat(bundle.schemaVersion()).isEqualTo(RuleTemplateBundle.CURRENT_SCHEMA_VERSION);
        assertThat(bundle.projectCode()).isEqualTo(project.getCode());
        assertThat(bundle.templates()).hasSize(2);

        byte[] pack = objectMapper.writeValueAsBytes(Map.of(
                "schemaVersion", 1,
                "templates", List.of(
                        Map.of("name", "订单模板", "resourceType", "HTTP",
                                "payload", HTTP_PAYLOAD.replace("\\\"id\\\":1", "\\\"id\\\":9")),
                        Map.of("name", "新增模板", "resourceType", "METHOD",
                                "payload", METHOD_PAYLOAD))));

        RuleTemplateImportPreview preview = templateService.dryRun(project.getId(), pack);
        assertThat(preview.total()).isEqualTo(2);
        assertThat(preview.create()).isEqualTo(1);
        assertThat(preview.update()).isEqualTo(1);
        assertThat(preview.conflicts()).hasSize(1);

        RuleTemplateImportResult merged = templateService.execute(project.getId(), pack, "merge");
        assertThat(merged.created()).isEqualTo(1);
        assertThat(merged.updated()).isEqualTo(1);
        assertThat(templateService.list(project.getId()))
                .extracting(RuleTemplate::getName)
                .containsExactlyInAnyOrder("订单模板", "本地独有", "新增模板");
        assertThat(templateService.list(project.getId()).stream()
                .filter(item -> item.getId().equals(existing.getId()))
                .findFirst().orElseThrow().getPayload())
                .contains("\\\"id\\\":9");

        RuleTemplateImportResult copied = templateService.execute(project.getId(), pack, "copy");
        assertThat(copied.created()).isEqualTo(2);
        assertThat(copied.updated()).isEqualTo(0);
        assertThat(templateService.list(project.getId()))
                .extracting(RuleTemplate::getName)
                .contains("订单模板 (副本)", "新增模板 (副本)");
    }

    @Test
    void invalidPackIsRejectedBeforeAnyWrite() throws Exception {
        Project project = project("TPLBADPACK");
        byte[] pack = objectMapper.writeValueAsBytes(Map.of(
                "schemaVersion", 1,
                "templates", List.of(
                        Map.of("name", "正常", "resourceType", "HTTP", "payload", HTTP_PAYLOAD),
                        Map.of("name", "缺方法", "resourceType", "HTTP",
                                "payload", "{\"path\":\"/broken\"}"))));

        assertThatThrownBy(() -> templateService.dryRun(project.getId(), pack))
                .isInstanceOf(ImportException.class);
        assertThatThrownBy(() -> templateService.execute(project.getId(), pack, "merge"))
                .isInstanceOf(ImportException.class);
        assertThat(templateService.list(project.getId())).isEmpty();
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }
}