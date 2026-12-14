package com.example.mockagent.record;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** One captured outbound request/response pair, already redacted and size-capped. */
public class RecordedExchange {

    public String method;
    public String path;
    public String query;
    public String targetHost;
    public Map<String, List<String>> requestHeaders;
    public String requestBody;
    public boolean requestTruncated;
    public boolean requestSkipped;
    public Integer status;
    public Map<String, List<String>> responseHeaders;
    public String responseBody;
    public boolean responseTruncated;
    public boolean responseSkipped;
    public String contentType;
    public long durationMs;
    public String recordedAt = Instant.now().toString();
}
