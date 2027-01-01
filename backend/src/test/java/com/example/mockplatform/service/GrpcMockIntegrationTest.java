package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import io.grpc.CallOptions;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * gRPC mock（R44）：独立端口上的字节编组 unary 服务，复用 HTTP 规则表（路径 /pkg.Service/Method）。
 * 覆盖：文本与 base64 响应体、优先级与路径精确匹配、方法过滤（仅 POST/ANY）、grpc-status 响应头
 * 返回错误、禁用规则/未注册方法/未知项目/未知环境/生产环境/缺项目头的错误码、刷新重建与规则删除。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:grpc-mock;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.log.cleanup.enabled=false",
        "mock.grpc.enabled=true",
        "mock.grpc.port=0"
})
class GrpcMockIntegrationTest {

    private static final MethodDescriptor.Marshaller<byte[]> RAW_MARSHALLER =
            new MethodDescriptor.Marshaller<>() {
                @Override
                public InputStream stream(byte[] value) {
                    return new ByteArrayInputStream(value == null ? new byte[0] : value);
                }

                @Override
                public byte[] parse(InputStream stream) {
                    try {
                        return stream.readAllBytes();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            };

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private GrpcMockServer grpcMockServer;

    @Test
    void unaryRuleReturnsTextAndBase64Payloads() {
        Project project = project("GREET");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        createRule(project, "/demo.Greeter/SayHello", "POST", "hello-grpc", null, 0, true);
        createRule(project, "/demo.Greeter/Binary", "POST", "base64:AAECAw==", null, 0, true);

        Map<String, Object> refreshed = grpcMockServer.refreshNow();
        assertThat(refreshed.get("running")).isEqualTo(true);
        assertThat(grpcMockServer.boundPort()).isGreaterThan(0);
        assertThat(grpcMockServer.registeredMethodPaths())
                .contains("/demo.Greeter/SayHello", "/demo.Greeter/Binary");

        byte[] text = call(project.getCode(), env.getCode(), "/demo.Greeter/SayHello", "ping");
        assertThat(new String(text, StandardCharsets.UTF_8)).isEqualTo("hello-grpc");

        byte[] binary = call(project.getCode(), env.getCode(), "/demo.Greeter/Binary", "ping");
        assertThat(binary).containsExactly(0, 1, 2, 3);
    }

    @Test
    void errorStatusHeadersReturnGrpcError() {
        Project project = project("GERR");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        createRule(project, "/demo.Greeter/Fail", "POST", "",
                Map.of("grpc-status", List.of("5"), "grpc-message", List.of("order not found")),
                0, true);
        grpcMockServer.refreshNow();

        StatusRuntimeException thrown = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Greeter/Fail", "ping"), StatusRuntimeException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(thrown.getStatus().getDescription()).isEqualTo("order not found");
    }

    @Test
    void priorityAndMethodFilterAndExactPath() {
        Project project = project("GPRI");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        createRule(project, "/demo.Greeter/Pick", "POST", "low", null, 1, true);
        createRule(project, "/demo.Greeter/Pick", "POST", "high", null, 10, true);
        // GET 规则不服务 gRPC（只认 POST/ANY）
        createRule(project, "/demo.Greeter/GetOnly", "GET", "nope", null, 0, true);
        grpcMockServer.refreshNow();

        assertThat(new String(call(project.getCode(), env.getCode(), "/demo.Greeter/Pick", "x"),
                StandardCharsets.UTF_8)).isEqualTo("high");

        StatusRuntimeException thrown = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Greeter/GetOnly", "x"), StatusRuntimeException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(thrown.getStatus().getDescription()).contains("MOCK_GRPC_NO_RULE");
    }

    @Test
    void disabledRuleBadBase64AndMissingRuleFailAsExpected() {
        Project project = project("GBAD");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        createRule(project, "/demo.Greeter/Disabled", "POST", "never", null, 0, false);
        createRule(project, "/demo.Greeter/BadB64", "POST", "base64:@@@@", null, 0, true);
        grpcMockServer.refreshNow();

        StatusRuntimeException disabled = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Greeter/Disabled", "x"), StatusRuntimeException.class);
        assertThat(disabled.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(disabled.getStatus().getDescription()).contains("MOCK_GRPC_NO_RULE");

        StatusRuntimeException badB64 = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Greeter/BadB64", "x"), StatusRuntimeException.class);
        assertThat(badB64.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(badB64.getStatus().getDescription()).isEqualTo("MOCK_GRPC_BAD_BASE64");

        StatusRuntimeException unknownMethod = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Greeter/Nope", "x"), StatusRuntimeException.class);
        assertThat(unknownMethod.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
    }

    @Test
    void projectEnvAndProductionGuardsReturnExpectedCodes() {
        Project project = project("GGUARD");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("prodgrpc", "生产", null, true));
        createRule(project, "/demo.Greeter/Guard", "POST", "ok", null, 0, true);
        grpcMockServer.refreshNow();

        // 缺 x-mock-project
        StatusRuntimeException noProjectHeader = catchThrowableOfType(
                () -> call(null, env.getCode(), "/demo.Greeter/Guard", "x"), StatusRuntimeException.class);
        assertThat(noProjectHeader.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(noProjectHeader.getStatus().getDescription()).contains("MOCK_GRPC_PROJECT_REQUIRED");

        // 未知项目
        StatusRuntimeException unknownProject = catchThrowableOfType(
                () -> call("NO-SUCH-PROJECT", env.getCode(), "/demo.Greeter/Guard", "x"), StatusRuntimeException.class);
        assertThat(unknownProject.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(unknownProject.getStatus().getDescription()).contains("MOCK_PROJECT_NOT_FOUND");

        // 未知环境
        StatusRuntimeException unknownEnv = catchThrowableOfType(
                () -> call(project.getCode(), "no-such-env", "/demo.Greeter/Guard", "x"), StatusRuntimeException.class);
        assertThat(unknownEnv.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(unknownEnv.getStatus().getDescription()).contains("MOCK_ENV_NOT_FOUND");

        // 生产环境
        StatusRuntimeException production = catchThrowableOfType(
                () -> call(project.getCode(), "prodgrpc", "/demo.Greeter/Guard", "x"), StatusRuntimeException.class);
        assertThat(production.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(production.getStatus().getDescription()).contains("PRODUCTION_ENVIRONMENT");
    }

    @Test
    void removedRuleDropsMethodAfterRefresh() {
        Project project = project("GDROP");
        Environment env = projectService.getDefaultEnvironment(project.getId());
        HttpMockRule rule = createRule(project, "/demo.Drop/Once", "POST", "bye", null, 0, true);
        grpcMockServer.refreshNow();
        assertThat(new String(call(project.getCode(), env.getCode(), "/demo.Drop/Once", "x"),
                StandardCharsets.UTF_8)).isEqualTo("bye");

        httpRuleService.delete(rule.getId());
        grpcMockServer.refreshNow();
        assertThat(grpcMockServer.registeredMethodPaths()).doesNotContain("/demo.Drop/Once");

        StatusRuntimeException gone = catchThrowableOfType(
                () -> call(project.getCode(), env.getCode(), "/demo.Drop/Once", "x"), StatusRuntimeException.class);
        assertThat(gone.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
    }

    // ------------------------------------------------------------------ helpers

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpMockRule createRule(Project project, String path, String method, String responseBody,
                                    Map<String, List<String>> responseHeaders, int priority,
                                    boolean enabled) {
        return httpRuleService.create(project.getId(), new HttpRuleRequest(
                "grpc-" + path.replace('/', '-'), path, method, null, null,
                "NONE", null, 200, "application/grpc", responseBody,
                responseHeaders, 0, priority, enabled, null, null, true,
                null, null, null, null, null));
    }

    private byte[] call(String projectCode, String envCode, String fullMethod, String requestText) {
        MethodDescriptor<byte[], byte[]> descriptor = MethodDescriptor
                .<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(fullMethod.startsWith("/") ? fullMethod.substring(1) : fullMethod)
                .setRequestMarshaller(RAW_MARSHALLER)
                .setResponseMarshaller(RAW_MARSHALLER)
                .build();
        Metadata headers = new Metadata();
        Metadata.Key<String> projectKey =
                Metadata.Key.of("x-mock-project", Metadata.ASCII_STRING_MARSHALLER);
        Metadata.Key<String> envKey =
                Metadata.Key.of("x-mock-env", Metadata.ASCII_STRING_MARSHALLER);
        if (projectCode != null) {
            headers.put(projectKey, projectCode);
        }
        if (envCode != null) {
            headers.put(envKey, envCode);
        }
        ManagedChannel channel = ManagedChannelBuilder
                .forAddress("127.0.0.1", grpcMockServer.boundPort())
                .usePlaintext()
                .build();
        try {
            io.grpc.Channel intercepted = ClientInterceptors.intercept(channel,
                    MetadataUtils.newAttachHeadersInterceptor(headers));
            return ClientCalls.blockingUnaryCall(intercepted, descriptor, CallOptions.DEFAULT,
                    requestText.getBytes(StandardCharsets.UTF_8));
        } finally {
            channel.shutdownNow();
        }
    }
}
