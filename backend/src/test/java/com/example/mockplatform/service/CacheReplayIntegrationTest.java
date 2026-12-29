package com.example.mockplatform.service;

import com.example.mockplatform.dto.CacheSetRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.entity.CacheEntry;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.CacheEntryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Round-17 CACHE 替代验证路径：get 日志按缓存工作台的同一入口真实重读一次（LIVE，会留下新日志，
 * 并对照原始记录结果回答「现在这个 key 还命中吗、值是什么、是不是已过期」）；写操作（set/delete/
 * flush）拒绝重放但给出结构化原因 + 该 key 的当前状态 + 下一步指引；生产环境的读取重放单独拒绝。
 * 与 {@link LogReplayIntegrationTest} 共享「拒绝必须是 reason+advice，绝不裸失败」的契约。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:cache-replay;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class CacheReplayIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private CacheService cacheService;
    @Autowired
    private LogService logService;
    @Autowired
    private LogReplayService logReplayService;
    @Autowired
    private CacheEntryRepository cacheRepository;

    @Test
    void aCacheGetLogReplaysAsALiveReadAndLeavesANewLogRow() {
        Project project = project("CACHEGET");
        cacheService.set(project.getId(), new CacheSetRequest("order:1001", "{\"amount\":100}", 3600), null);
        cacheService.get(project.getId(), "order:1001", null);
        int before = cacheLogs(project.getId()).size();

        Map<String, Object> row = replay(project.getId(), "get order:1001");

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("kind", "CACHE")
                .containsEntry("mode", "LIVE")
                .containsEntry("action", "get")
                .containsEntry("key", "order:1001")
                .containsEntry("hit", true)
                .containsEntry("environment", "default")
                .containsEntry("originalResult", "HIT")
                .containsEntry("missReason", null);
        assertThat((String) row.get("valuePreview")).contains("\"amount\":100");
        assertThat((String) row.get("note")).contains("重新读取").contains("新日志");
        assertThat(row.get("expireAt")).isNotNull();
        // Live read means the evidence chain grows, exactly like the console workbench read.
        assertThat(cacheLogs(project.getId())).hasSize(before + 1);
    }

    @Test
    void aCacheGetReplayAnswersExpiryAgainstTheOriginalHit() {
        Project project = project("CACHEEXP");
        cacheService.set(project.getId(), new CacheSetRequest("session:7", "{\"role\":\"admin\"}", 3600), null);
        cacheService.get(project.getId(), "session:7", null);
        expire("session:7", project.getId());

        Map<String, Object> row = replay(project.getId(), "get session:7");

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("hit", false)
                .containsEntry("missReason", "EXPIRED")
                .containsEntry("originalResult", "HIT");
        assertThat(row.get("expireAt")).isNotNull();
        assertThat((String) row.get("valuePreview")).isNull();
        // CacheService.get lazily evicts the expired entry, so the state now really is "no value".
        assertThat(cacheService.peek(project.getId(), "session:7", null)).isNull();
    }

    @Test
    void aMissingKeyStillAnswersKeyNotFoundInsteadOfFailing() {
        Project project = project("CACHEMISS");
        cacheService.get(project.getId(), "ghost:1", null);

        Map<String, Object> row = replay(project.getId(), "get ghost:1");

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("hit", false)
                .containsEntry("missReason", "KEY_NOT_FOUND")
                .containsEntry("originalResult", "MISS");
        assertThat(row.get("expireAt")).isNull();
    }

    @Test
    void writeOperationsRefuseButCarryTheCurrentKeyState() {
        Project project = project("CACHESET");
        cacheService.set(project.getId(), new CacheSetRequest("user:9", "{\"v\":1}", 0), null);

        Map<String, Object> setRow = replay(project.getId(), "set user:9");
        assertThat(setRow)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "CACHE_WRITE_NOT_REPLAYABLE")
                .containsEntry("key", "user:9")
                .containsEntry("currentExists", true)
                .containsEntry("currentExpireAt", "不过期");
        assertThat((String) setRow.get("reason")).contains("文本摘要");
        assertThat((String) setRow.get("advice")).contains("缓存 Mock");
        assertThat((String) setRow.get("currentValuePreview")).contains("\"v\":1");

        cacheService.delete(project.getId(), "user:9", null);
        Map<String, Object> deleteRow = replay(project.getId(), "delete user:9");
        assertThat(deleteRow)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "CACHE_WRITE_NOT_REPLAYABLE")
                .containsEntry("currentExists", false);

        cacheService.set(project.getId(), new CacheSetRequest("keep:1", "x", null), null);
        cacheService.flush(project.getId(), null);
        Map<String, Object> flushRow = replay(project.getId(), "flush");
        assertThat(flushRow)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "CACHE_WRITE_NOT_REPLAYABLE");
        assertThat((String) flushRow.get("reason")).contains("整个环境");
        // flush has no single key, so no state lines are invented for it.
        assertThat(flushRow).doesNotContainKey("currentExists");
        // 拒绝路径不写任何缓存：flush 之后 keep:1 依旧不在，重放没有偷偷把它种回来。
        assertThat(cacheService.peek(project.getId(), "keep:1", null)).isNull();
    }

    @Test
    void aProductionCacheGetRefusesWithItsOwnReason() {
        Project project = project("CACHEPROD");
        projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("prod", "生产", null, true));
        logService.record(project.getId(), "prod", "CACHE", "get order:1", false, null, null,
                "KEY_NOT_FOUND", "get key=order:1", null, null, "MISS", 1L);

        Map<String, Object> row = replay(project.getId(), "get order:1");

        assertThat(row)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "CACHE_PRODUCTION");
        assertThat((String) row.get("advice")).contains("非生产环境");
        assertThat(cacheLogs(project.getId())).hasSize(1);
    }

    // ---------------------------------------------------------------- helpers

    private Map<String, Object> replay(Long projectId, String target) {
        InvocationLog entry = cacheLogs(projectId).stream()
                .filter(log -> target.equals(log.getTarget()))
                .reduce((first, second) -> second) // newest matching row
                .orElseThrow(() -> new AssertionError("no CACHE log with target " + target));
        return logReplayService.replay(projectId, entry.getId(), port);
    }

    private List<InvocationLog> cacheLogs(Long projectId) {
        return logService.query(projectId, "CACHE", null, null, null, 0, 50).getContent();
    }

    private void expire(String key, Long projectId) {
        Long envId = projectService.resolveEnvironment(projectId, null).getId();
        CacheEntry entry = cacheRepository
                .findByProjectIdAndEnvironmentIdAndCacheKey(projectId, envId, key)
                .orElseThrow(() -> new AssertionError("cache entry missing: " + key));
        entry.setExpireAt(Instant.now().minusSeconds(60));
        cacheRepository.saveAndFlush(entry);
    }

    private Project project(String code) {
        return projectService.create(new com.example.mockplatform.dto.ProjectRequest(
                code + System.nanoTime(), "cache replay", "round 17"));
    }
}
