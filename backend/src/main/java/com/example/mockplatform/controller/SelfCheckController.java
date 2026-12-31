package com.example.mockplatform.controller;

import com.example.mockplatform.service.SelfMonitorService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 自监控（R36）：免登录只读自检端点，供运维脚本 / 探针轮询。
 * 每项检查独立容错：单项失败整体降级为 DEGRADED，不隐藏错误细节。
 */
@RestController
@RequestMapping("/api/self-check")
public class SelfCheckController {

    private final SelfMonitorService selfMonitorService;

    public SelfCheckController(SelfMonitorService selfMonitorService) {
        this.selfMonitorService = selfMonitorService;
    }

    @GetMapping
    public Map<String, Object> selfCheck() {
        return selfMonitorService.selfCheck();
    }
}
