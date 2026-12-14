package com.example.mockplatform.controller;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.OpenApiResponseContractService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Read-only response contract validation for one environment. VIEW permission is enough because
 * neither the document nor the rules are modified.
 */
@RestController
@RequestMapping("/api")
public class OpenApiContractController {

    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private final OpenApiResponseContractService contractService;
    private final ProjectGuard projectGuard;

    public OpenApiContractController(OpenApiResponseContractService contractService,
                                     ProjectGuard projectGuard) {
        this.contractService = contractService;
        this.projectGuard = projectGuard;
    }

    @PostMapping(value = "/projects/{projectId}/http-rules/contract/openapi",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> validate(@PathVariable Long projectId,
                                        @RequestParam("file") MultipartFile file,
                                        @RequestParam("environmentId") Long environmentId) {
        Environment environment = projectGuard.requireRequestedEnvironment(
                projectId, environmentId, AccessLevel.VIEW);
        if (file == null || file.isEmpty()) {
            throw ImportException.validation("请选择 OpenAPI/Swagger 文件",
                    List.of(new ImportError("file", null, "file", "文件不能为空")));
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw ImportException.tooLarge(file.getSize());
        }
        try {
            return contractService.validate(environment, file.getBytes());
        } catch (IOException e) {
            throw ImportException.validation("读取文件失败",
                    List.of(new ImportError("file", null, "file",
                            "读取文件失败：" + e.getMessage())));
        }
    }
}
