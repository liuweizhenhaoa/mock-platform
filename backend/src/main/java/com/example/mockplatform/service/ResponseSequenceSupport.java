package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Validation and normalisation for stateful response sequences. Shared by the rule editor,
 * OpenAPI import and the mock runtime so every entry point applies the same limits.
 */
public final class ResponseSequenceSupport {

    public static final int MAX_STEPS = 20;
    public static final int MAX_STEP_BODY_CHARS = 256 * 1024;
    public static final int MAX_TOTAL_BODY_CHARS = 1024 * 1024;
    public static final int MAX_CONTENT_TYPE_LENGTH = 128;
    public static final int MIN_STATUS = 100;
    public static final int MAX_STATUS = 599;
    public static final int MAX_DELAY_MS = 60000;
    public static final int MIN_WEIGHT = 1;
    public static final int MAX_WEIGHT = 1000;

    private ResponseSequenceSupport() {
    }

    /** Null/blank and empty step lists mean "no sequence"; any other invalid value is rejected. */
    public static ResponseSequence normalize(ResponseSequence input) {
        if (input == null || input.steps() == null || input.steps().isEmpty()) {
            return null;
        }
        if (input.steps().size() > MAX_STEPS) {
            throw new IllegalArgumentException("响应序列最多 " + MAX_STEPS + " 步");
        }
        String mode = input.mode() == null ? "" : input.mode().trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty()) {
            mode = ResponseSequence.MODE_LAST;
        }
        if (!ResponseSequence.MODE_LAST.equals(mode)
                && !ResponseSequence.MODE_LOOP.equals(mode)
                && !ResponseSequence.MODE_RANDOM.equals(mode)) {
            throw new IllegalArgumentException(
                    "响应序列模式只支持 last（跑完固定最后一步）、loop（循环）或 random（按权重随机）");
        }
        List<ResponseStep> steps = new ArrayList<>(input.steps().size());
        int totalBodyChars = 0;
        for (int index = 0; index < input.steps().size(); index++) {
            ResponseStep step = input.steps().get(index);
            if (step == null) {
                throw new IllegalArgumentException("响应序列第 " + (index + 1) + " 步不能为空");
            }
            Integer status = step.statusCode();
            if (status != null && (status < MIN_STATUS || status > MAX_STATUS)) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步状态码需在 " + MIN_STATUS + "-" + MAX_STATUS + " 之间");
            }
            Integer delay = step.delayMs();
            if (delay != null && (delay < 0 || delay > MAX_DELAY_MS)) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步延迟需在 0-" + MAX_DELAY_MS + " ms 之间");
            }
            Integer weight = step.weight();
            if (weight != null && (weight < MIN_WEIGHT || weight > MAX_WEIGHT)) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步权重需在 " + MIN_WEIGHT + "-" + MAX_WEIGHT + " 之间");
            }
            String contentType = step.contentType() == null ? null : step.contentType().trim();
            if (contentType != null && contentType.length() > MAX_CONTENT_TYPE_LENGTH) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步 Content-Type 不能超过 "
                                + MAX_CONTENT_TYPE_LENGTH + " 个字符");
            }
            String body = step.responseBody();
            if (body != null) {
                totalBodyChars += body.length();
                if (body.length() > MAX_STEP_BODY_CHARS) {
                    throw new IllegalArgumentException(
                            "响应序列第 " + (index + 1) + " 步响应体超过 "
                                    + (MAX_STEP_BODY_CHARS / 1024) + "KB");
                }
            }
            Map<String, List<String>> headers;
            try {
                headers = ResponseHeaderPolicy.validateAndSanitize(step.responseHeaders());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步响应头不合法：" + e.getMessage());
            }
            FaultInjection stepFault;
            try {
                // Explicit "none" is kept: it means "this step answers normally even though the
                // rule itself carries a fault", which a null (inherit) step must not be confused with.
                stepFault = FaultInjectionSupport.normalizeForStep(step.faultInjection());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "响应序列第 " + (index + 1) + " 步故障注入不合法：" + e.getMessage());
            }
            steps.add(new ResponseStep(status, contentType, body, headers, delay, weight, stepFault));
        }
        if (totalBodyChars > MAX_TOTAL_BODY_CHARS) {
            throw new IllegalArgumentException(
                    "响应序列所有步骤响应体合计不能超过 " + (MAX_TOTAL_BODY_CHARS / 1024) + "KB");
        }
        return new ResponseSequence(mode, List.copyOf(steps));
    }

    /** Weight used by the random mode; a missing weight means 1 so old documents stay valid. */
    public static int weightOf(ResponseStep step) {
        return step == null || step.weight() == null ? 1 : step.weight();
    }
}
