package com.example.mockplatform.controller;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.LogReplayRequest;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.LogCsvWriter;
import com.example.mockplatform.service.LogReplayService;
import com.example.mockplatform.service.LogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects/{projectId}/logs")
public class LogController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final LogService logService;
    private final ProjectGuard projectGuard;
    private final LogReplayService logReplayService;

    public LogController(LogService logService, ProjectGuard projectGuard,
                         LogReplayService logReplayService) {
        this.logService = logService;
        this.projectGuard = projectGuard;
        this.logReplayService = logReplayService;
    }

    @GetMapping
    public Page<InvocationLog> list(@PathVariable Long projectId,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(required = false) Boolean matched,
                                    @RequestParam(required = false) String environment,
                                    @RequestParam(required = false) String instanceId,
                                    @RequestParam(required = false) String traceId,
                                    @RequestParam(required = false) String tradeBatch,
                                    @RequestParam(required = false) String headerName,
                                    @RequestParam(required = false) String headerValue,
                                    @RequestParam(required = false) Long ruleId,
                                    @RequestParam(required = false) String path,
                                    @RequestParam(required = false) Boolean fault,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        if (environment != null && !environment.isBlank()) {
            // Historical filters must keep accepting unknown codes: ENV_NOT_FOUND diagnostics are
            // stored under the requested code. Existing private environments stay hidden.
            projectGuard.requireExistingEnvironmentCodeForRead(projectId, environment);
            return logService.query(projectId, type, matched, environment, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, fault, page, size);
        }
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            return logService.queryScoped(projectId, type, matched,
                    projectGuard.accessibleEnvironmentCodes(projectId), instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, fault, page, size);
        }
        return logService.query(projectId, type, matched, null, instanceId, traceId,
                ruleId, path, tradeBatch, headerName, headerValue, fault, page, size);
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@PathVariable Long projectId,
                                         @RequestParam(required = false) String type,
                                         @RequestParam(required = false) Boolean matched,
                                         @RequestParam(required = false) String environment,
                                         @RequestParam(required = false) String instanceId,
                                         @RequestParam(required = false) String traceId,
                                         @RequestParam(required = false) String tradeBatch,
                                         @RequestParam(required = false) String headerName,
                                         @RequestParam(required = false) String headerValue,
                                         @RequestParam(required = false) Long ruleId,
                                         @RequestParam(required = false) String path,
                                         @RequestParam(required = false) Boolean fault) {
        LogService.LogExport export;
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireExistingEnvironmentCodeForRead(projectId, environment);
            export = logService.export(projectId, type, matched, environment, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, fault);
        } else if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            export = logService.exportScoped(projectId, type, matched,
                    projectGuard.accessibleEnvironmentCodes(projectId), instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, fault);
        } else {
            export = logService.export(projectId, type, matched, null, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, fault);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("invocation-logs-" + projectId + "-"
                        + LocalDateTime.now().format(FILE_TIME) + ".csv", StandardCharsets.UTF_8)
                .build());
        headers.set("X-Export-Count", String.valueOf(export.rows().size()));
        headers.set("X-Export-Truncated", String.valueOf(export.truncated()));
        return new ResponseEntity<>(LogCsvWriter.write(export.rows()), headers, HttpStatus.OK);
    }

    @GetMapping("/{logId}")
    public InvocationLog detail(@PathVariable Long projectId, @PathVariable Long logId) {
        return requireVisibleLog(projectId, logId);
    }

    /**
     * Replays one or many recorded invocations. HTTP goes through the live mock chain (a new log
     * row with the usual X-Mock evidence), MQ re-publishes through the topic publish path, and
     * METHOD is a dry-run re-evaluation against the current rules. Rows that cannot be replayed
     * come back with a plain-language reason and advice instead of failing the whole batch.
     */
    @PostMapping("/replay")
    public Map<String, Object> replay(@PathVariable Long projectId,
                                      @Valid @RequestBody LogReplayRequest request,
                                      HttpServletRequest httpServletRequest) {
        projectGuard.requireProject(projectId);
        List<Map<String, Object>> results = new ArrayList<>();
        int replayed = 0;
        for (Long logId : request.logIds()) {
            Map<String, Object> row;
            try {
                requireVisibleLog(projectId, logId);
            } catch (NotFoundException hidden) {
                row = new LinkedHashMap<>();
                row.put("logId", logId);
                row.put("replayable", false);
                row.put("reasonCode", "LOG_NOT_VISIBLE");
                row.put("reason", "日志不存在，或属于你无权查看的环境");
                row.put("advice", "刷新列表后重试");
                results.add(row);
                continue;
            }
            row = logReplayService.replay(projectId, logId, httpServletRequest.getLocalPort());
            if (Boolean.TRUE.equals(row.get("replayable"))) {
                replayed++;
            }
            results.add(row);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("results", results);
        response.put("replayed", replayed);
        response.put("refused", results.size() - replayed);
        return response;
    }

    private InvocationLog requireVisibleLog(Long projectId, Long logId) {
        projectGuard.requireProject(projectId);
        InvocationLog entry = logService.get(projectId, logId);
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            List<String> codes = projectGuard.accessibleEnvironmentCodes(projectId);
            boolean visible = entry.getEnvironment() != null && codes.contains(entry.getEnvironment());
            if (!visible) {
                throw new NotFoundException("Invocation log " + logId + " not found");
            }
        }
        return entry;
    }
}
