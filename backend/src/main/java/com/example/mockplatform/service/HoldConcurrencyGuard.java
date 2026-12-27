package com.example.mockplatform.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 防误配置的「挂起并发」护栏：慢响应 delayMs 与超时故障 holdMs 都在 Tomcat 请求线程里
 * {@code Thread.sleep}，单条配错的高频接口可以把整个线程池（默认 200）挂满，连控制台
 * /api 都失去响应。这里给同时在挂起的请求数设一个上限（默认 64，0 = 不限制），
 * 只防误配置：正常 1-60s 挂起在限内行为完全不变。超限的请求不排队等待，而是由调用方
 * （HttpMockService）跳过挂起直接应答/断连，并带 {@link #HEADER} 头与日志说明，
 * 绝不静默地伪装成「没有配故障/没配慢响应」。
 */
@Component
public class HoldConcurrencyGuard {

    /** 挂起被跳过时回给调用方的证据头（值为 delay 或 timeout）。 */
    public static final String HEADER = "X-Mock-Hold-Throttled";

    private final int limit;
    private final AtomicInteger inFlight = new AtomicInteger();

    public HoldConcurrencyGuard(@Value("${mock.fault.hold-max-concurrent:64}") int limit) {
        this.limit = Math.max(0, limit);
    }

    /** 取得一个挂起名额；false 表示已到上限，调用方应跳过挂起而不是排队。 */
    public boolean tryBegin() {
        if (limit <= 0) {
            return true;
        }
        while (true) {
            int current = inFlight.get();
            if (current >= limit) {
                return false;
            }
            if (inFlight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void end() {
        if (limit > 0) {
            inFlight.decrementAndGet();
        }
    }

    public int inFlight() {
        return inFlight.get();
    }

    public int limit() {
        return limit;
    }
}
