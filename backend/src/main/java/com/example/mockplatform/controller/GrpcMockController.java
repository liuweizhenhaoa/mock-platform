package com.example.mockplatform.controller;

import com.example.mockplatform.service.GrpcMockServer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * gRPC mock 运维端点（R44）：查看状态与手动触发服务注册刷新。
 *
 * <p>gRPC 服务端默认关闭（{@code mock.grpc.enabled=false}，端口 {@code mock.grpc.port=9091}）。
 * 启用后规则表里 {@code /pkg.Service/Method} 形态的路径自动注册为 gRPC 方法；新增/删除这类规则
 * 后台每秒自动重建，急用可 POST {@code /api/grpc-mock/refresh} 立即刷新。</p>
 */
@RestController
@RequestMapping("/api/grpc-mock")
public class GrpcMockController {

    private final GrpcMockServer grpcMockServer;

    public GrpcMockController(GrpcMockServer grpcMockServer) {
        this.grpcMockServer = grpcMockServer;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return grpcMockServer.status();
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        return grpcMockServer.refreshNow();
    }
}
