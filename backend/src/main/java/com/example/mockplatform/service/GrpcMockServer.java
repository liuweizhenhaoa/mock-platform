package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * gRPC mock（R44）：在独立端口（{@code mock.grpc.port}，默认 9091；{@code mock.grpc.enabled}
 * 默认 false）上起一个 gRPC 服务端，复用 HTTP 规则表作为数据源——路径写成
 * {@code /pkg.Service/Method} 的规则即为该 gRPC 方法的 mock。
 *
 * <p>协议要点：自建按字节编组的 unary handler（{@code byte[]} 原样进出），不依赖 proto 描述符；
 * 调用方用 gRPC metadata {@code x-mock-project}（必填）与 {@code x-mock-env}（缺省 default）选项目
 * 与环境，生产环境返回 {@code PERMISSION_DENIED PRODUCTION_ENVIRONMENT}。规则按「POST 或 ANY 方法 +
 * 路径完全相等 + 启用 + 未过期」匹配，优先级降序、同优先级 id 升序取第一条。</p>
 *
 * <p>响应体：规则 responseBody 为回答消息的字节——原样按 UTF-8 编码；若以 {@code base64:} 开头则解
 * 码为原始二进制（供 protobuf 等二进制载荷使用）；空响应体表示零字节消息。错误可用规则响应头
 * {@code grpc-status}（非 0 数字）与 {@code grpc-message} 返回 gRPC 错误状态。未匹配到规则返回
 * {@code UNIMPLEMENTED MOCK_GRPC_NO_RULE /svc/method}。</p>
 *
 * <p>动态注册：gRPC 服务/方法名必须在启动时注册，规则表里 {@code /svc/method} 形态的路径集合一变
 * （新增/删除规则）就重建服务端；另起线程每秒比对一次签名，也接受 {@code POST /api/grpc-mock/refresh}
 * 立即刷新。规则内容（响应体/开关/优先级）改动不需要重建，每次调用实时查库。</p>
 */
@Component
public class GrpcMockServer {

    private static final Logger log = LoggerFactory.getLogger(GrpcMockServer.class);

    /**
     * 规则路径形态：/pkg.Service/Method。服务名必须含至少一个点号（gRPC 全限定服务名惯例），
     * 避免把 /api/search 这类普通两段 HTTP 规则误注册成 gRPC 服务。
     */
    private static final Pattern GRPC_PATH = Pattern.compile(
            "^/([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/([A-Za-z0-9_]+)$");

    private static final Metadata.Key<String> PROJECT_KEY =
            Metadata.Key.of("x-mock-project", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> ENV_KEY =
            Metadata.Key.of("x-mock-env", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<Metadata> METADATA_KEY = Context.key("mock-grpc-metadata");

    private static final ServerInterceptor METADATA_INTERCEPTOR = new ServerInterceptor() {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call, Metadata headers,
                ServerCallHandler<ReqT, RespT> next) {
            return Contexts.interceptCall(Context.current().withValue(METADATA_KEY, headers),
                    call, headers, next);
        }
    };

    /** 字节原样进出：gRPC 只做 5 字节长度前缀分帧，消息体原样透传。 */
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
                        throw new IllegalStateException("读取 gRPC 消息失败", e);
                    }
                }
            };

    private final HttpMockRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final LogService logService;
    private final boolean enabled;
    private final int configuredPort;

    private volatile Server server;
    private volatile int boundPort;
    private volatile String currentSignature = "";
    private volatile Map<String, SortedSet<String>> currentServices = new TreeMap<>();
    private ScheduledExecutorService refresher;

    public GrpcMockServer(HttpMockRuleRepository ruleRepository,
                          ProjectRepository projectRepository,
                          ProjectService projectService,
                          LogService logService,
                          @Value("${mock.grpc.enabled:false}") boolean enabled,
                          @Value("${mock.grpc.port:9091}") int configuredPort) {
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.logService = logService;
        this.enabled = enabled;
        this.configuredPort = configuredPort;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 实际监听端口（未启动或禁用时为 0）；测试在 port=0 时据此取随机端口。 */
    public int boundPort() {
        return boundPort;
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            return;
        }
        refreshNow();
        refresher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "mock-grpc-refresh");
            thread.setDaemon(true);
            return thread;
        });
        refresher.scheduleWithFixedDelay(this::refreshIfChanged, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (refresher != null) {
            refresher.shutdownNow();
        }
        stopServer();
    }

    /** 状态（供 GET /api/grpc-mock/status）。禁用时 enabled=false、running=false、port=null。 */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("running", server != null);
        out.put("port", server != null ? boundPort : null);
        out.put("configuredPort", configuredPort);
        List<Map<String, Object>> services = new ArrayList<>();
        int methodCount = 0;
        for (Map.Entry<String, SortedSet<String>> entry : currentServices.entrySet()) {
            if (server == null) {
                break;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("service", entry.getKey());
            item.put("methods", new ArrayList<>(entry.getValue()));
            services.add(item);
            methodCount += entry.getValue().size();
        }
        out.put("services", services);
        out.put("serviceCount", services.size());
        out.put("methodCount", methodCount);
        return out;
    }

    /** 立即按当前规则重建（签名未变则不动），返回最新状态；禁用时只回状态。 */
    public synchronized Map<String, Object> refreshNow() {
        if (!enabled) {
            return status();
        }
        Map<String, SortedSet<String>> services;
        try {
            services = collectServices();
        } catch (Exception e) {
            log.warn("gRPC mock 规则读取失败：{}", e.getMessage());
            return status();
        }
        String signature = signatureOf(services);
        if (server != null && signature.equals(currentSignature)) {
            return status();
        }
        stopServer();
        if (services.isEmpty()) {
            currentServices = services;
            currentSignature = signature;
            return status();
        }
        try {
            NettyServerBuilder builder = NettyServerBuilder.forPort(configuredPort);
            int methods = 0;
            for (Map.Entry<String, SortedSet<String>> entry : services.entrySet()) {
                builder.addService(ServerInterceptors.intercept(
                        buildService(entry.getKey(), entry.getValue()), METADATA_INTERCEPTOR));
                methods += entry.getValue().size();
            }
            Server started = builder.build().start();
            server = started;
            boundPort = started.getPort();
            currentServices = services;
            currentSignature = signature;
            log.info("gRPC mock 已启动：端口 {}，服务 {} 个 / 方法 {} 个", boundPort,
                    services.size(), methods);
        } catch (Exception e) {
            log.warn("gRPC mock 启动失败：{}", e.getMessage());
            server = null;
            boundPort = 0;
        }
        return status();
    }

    private void refreshIfChanged() {
        try {
            String desired = signatureOf(collectServices());
            if (!Objects.equals(desired, currentSignature)) {
                refreshNow();
            }
        } catch (Exception e) {
            log.debug("gRPC mock 刷新检查失败：{}", e.getMessage());
        }
    }

    private synchronized void stopServer() {
        Server running = server;
        if (running == null) {
            return;
        }
        running.shutdown();
        try {
            if (!running.awaitTermination(2, TimeUnit.SECONDS)) {
                running.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.shutdownNow();
        }
        server = null;
        boundPort = 0;
    }

    /** 从所有规则的 path 收集 /service/method 结构（含停用规则，开关切换无需重建）。 */
    private Map<String, SortedSet<String>> collectServices() {
        Map<String, SortedSet<String>> services = new TreeMap<>();
        for (HttpMockRule rule : ruleRepository.findAll()) {
            String path = rule.getPath() == null ? "" : rule.getPath().trim();
            Matcher matcher = GRPC_PATH.matcher(path);
            if (matcher.matches()) {
                services.computeIfAbsent(matcher.group(1), key -> new TreeSet<>())
                        .add(matcher.group(2));
            }
        }
        return services;
    }

    private static String signatureOf(Map<String, SortedSet<String>> services) {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, SortedSet<String>> entry : services.entrySet()) {
            for (String method : entry.getValue()) {
                builder.append('/').append(entry.getKey()).append('/').append(method).append(';');
            }
        }
        return builder.toString();
    }

    private ServerServiceDefinition buildService(String serviceName, Collection<String> methodNames) {
        ServerServiceDefinition.Builder builder = ServerServiceDefinition.builder(serviceName);
        for (String methodName : methodNames) {
            String fullPath = "/" + serviceName + "/" + methodName;
            MethodDescriptor<byte[], byte[]> descriptor = MethodDescriptor
                    .<byte[], byte[]>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(serviceName + "/" + methodName)
                    .setRequestMarshaller(RAW_MARSHALLER)
                    .setResponseMarshaller(RAW_MARSHALLER)
                    .build();
            builder.addMethod(descriptor, ServerCalls.asyncUnaryCall(
                    (byte[] request, StreamObserver<byte[]> observer) ->
                            handleCall(fullPath, request, observer)));
        }
        return builder.build();
    }

    private void handleCall(String path, byte[] request, StreamObserver<byte[]> observer) {
        long startedAt = System.nanoTime();
        try {
            Metadata headers = METADATA_KEY.get();
            String projectCode = headers == null ? null : trimToNull(headers.get(PROJECT_KEY));
            if (projectCode == null) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("MOCK_GRPC_PROJECT_REQUIRED").asRuntimeException());
                return;
            }
            Project project = projectRepository.findByCode(projectCode).orElse(null);
            if (project == null) {
                observer.onError(Status.NOT_FOUND
                        .withDescription("MOCK_PROJECT_NOT_FOUND").asRuntimeException());
                return;
            }
            String envCode = headers == null ? null : trimToNull(headers.get(ENV_KEY));
            envCode = envCode == null ? "default" : envCode.toLowerCase(Locale.ROOT);
            Environment environment = projectService.findEnvironment(project.getId(), envCode)
                    .orElse(null);
            if (environment == null) {
                observer.onError(Status.NOT_FOUND
                        .withDescription("MOCK_ENV_NOT_FOUND").asRuntimeException());
                return;
            }
            if (environment.isProduction()) {
                observer.onError(Status.PERMISSION_DENIED
                        .withDescription(ProductionGuard.REASON).asRuntimeException());
                return;
            }
            HttpMockRule rule = matchRule(project, environment, path);
            if (rule == null) {
                logService.recordDetailed(project.getId(), environment.getCode(), "GRPC",
                        "GRPC " + path, false, null, null, "NO_RULE",
                        "gRPC unary " + length(request) + " bytes", "{}", null,
                        "gRPC 未命中规则：返回 UNIMPLEMENTED", elapsedMs(startedAt),
                        "GRPC", path, null, null);
                observer.onError(Status.UNIMPLEMENTED
                        .withDescription("MOCK_GRPC_NO_RULE " + path).asRuntimeException());
                return;
            }
            Integer grpcStatus = headerInt(rule, "grpc-status");
            if (grpcStatus != null && grpcStatus != 0) {
                String message = headerFirst(rule, "grpc-message");
                Status status = Status.fromCodeValue(grpcStatus)
                        .withDescription(message == null ? "MOCK_GRPC_ERROR" : message);
                logService.recordDetailed(project.getId(), environment.getCode(), "GRPC",
                        "GRPC " + path, true, rule.getId(), rule.getName(), null,
                        "gRPC unary " + length(request) + " bytes", "{}", null,
                        "gRPC 错误 status=" + grpcStatus + "（规则 " + rule.getName() + "）",
                        elapsedMs(startedAt), "GRPC", path, null, null);
                observer.onError(status.asRuntimeException());
                return;
            }
            byte[] payload;
            try {
                payload = payloadOf(rule);
            } catch (IllegalArgumentException e) {
                logService.recordDetailed(project.getId(), environment.getCode(), "GRPC",
                        "GRPC " + path, true, rule.getId(), rule.getName(), null,
                        "gRPC unary " + length(request) + " bytes", "{}", null,
                        "gRPC 响应体 base64 非法（规则 " + rule.getName() + "）",
                        elapsedMs(startedAt), "GRPC", path, null, null);
                observer.onError(Status.INTERNAL
                        .withDescription("MOCK_GRPC_BAD_BASE64").asRuntimeException());
                return;
            }
            logService.recordDetailed(project.getId(), environment.getCode(), "GRPC",
                    "GRPC " + path, true, rule.getId(), rule.getName(), null,
                    "gRPC unary " + length(request) + " bytes", "{}", null,
                    "gRPC 回复 " + payload.length + " 字节（规则 " + rule.getName() + "）",
                    elapsedMs(startedAt), "GRPC", path, null, null);
            observer.onNext(payload);
            observer.onCompleted();
        } catch (Exception e) {
            log.warn("gRPC mock 处理异常 {}：{}", path, e.getMessage());
            observer.onError(Status.INTERNAL
                    .withDescription("MOCK_GRPC_ERROR " + e.getMessage()).asRuntimeException());
        }
    }

    private HttpMockRule matchRule(Project project, Environment environment, String path) {
        Instant now = Instant.now();
        return ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId())
                .stream()
                .filter(rule -> path.equals(rule.getPath() == null ? null : rule.getPath().trim()))
                .filter(HttpMockRule::isEnabled)
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .filter(rule -> "POST".equalsIgnoreCase(rule.getMethod())
                        || "ANY".equalsIgnoreCase(rule.getMethod()))
                .findFirst()
                .orElse(null);
    }

    /** 响应体 → 回答字节：base64: 前缀解码原始二进制，其余按 UTF-8 文本。 */
    private static byte[] payloadOf(HttpMockRule rule) {
        String body = rule.getResponseBody() == null ? "" : rule.getResponseBody();
        if (body.startsWith("base64:")) {
            return Base64.getDecoder().decode(body.substring("base64:".length()).trim());
        }
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static String headerFirst(HttpMockRule rule, String name) {
        Map<String, List<String>> headers = rule.getResponseHeaders();
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                String value = entry.getValue().get(0);
                return value == null || value.isBlank() ? null : value.trim();
            }
        }
        return null;
    }

    private static Integer headerInt(HttpMockRule rule, String name) {
        String raw = headerFirst(rule, name);
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int length(byte[] value) {
        return value == null ? 0 : value.length;
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
    }

    /** 测试/诊断用：当前注册了哪些服务方法（与 status 同源）。 */
    public Set<String> registeredMethodPaths() {
        Set<String> out = new TreeSet<>();
        for (Map.Entry<String, SortedSet<String>> entry : currentServices.entrySet()) {
            for (String method : entry.getValue()) {
                out.add("/" + entry.getKey() + "/" + method);
            }
        }
        return out;
    }
}
