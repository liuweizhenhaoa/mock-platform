package com.example.mockplatform.dto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Request maps may be sent as JSON objects or as strings containing a JSON object. The latter is
 * what a client produces when it GETs a rule (stored maps are serialised as strings) and PUTs the
 * response back unchanged.
 */
class HttpRuleRequestJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void acceptsObjectFormForAllMapFields() throws Exception {
        HttpRuleRequest request = mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":{"X-Mock-Scenario":"pay-timeout"},
                 "matchQuery":{"channel":"wechat"},
                 "responseHeaders":{"X-Trace":["a","b"],"X-Single":"c"}}
                """, HttpRuleRequest.class);

        assertThat(request.matchHeaders()).isEqualTo(Map.of("X-Mock-Scenario", "pay-timeout"));
        assertThat(request.matchQuery()).isEqualTo(Map.of("channel", "wechat"));
        assertThat(request.responseHeaders()).isEqualTo(Map.of(
                "X-Trace", List.of("a", "b"), "X-Single", List.of("c")));
    }

    @Test
    void acceptsStringJsonFormForAllMapFields() throws Exception {
        HttpRuleRequest request = mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":"{\\"X-Mock-Scenario\\":\\"pay-timeout\\"}",
                 "matchQuery":"{\\"channel\\":\\"wechat\\"}",
                 "responseHeaders":"{\\"X-Trace\\":[\\"a\\",\\"b\\"],\\"X-Single\\":\\"c\\"}"}
                """, HttpRuleRequest.class);

        assertThat(request.matchHeaders()).isEqualTo(Map.of("X-Mock-Scenario", "pay-timeout"));
        assertThat(request.matchQuery()).isEqualTo(Map.of("channel", "wechat"));
        assertThat(request.responseHeaders()).isEqualTo(Map.of(
                "X-Trace", List.of("a", "b"), "X-Single", List.of("c")));
    }

    @Test
    void treatsNullMapFieldsAsNull() throws Exception {
        HttpRuleRequest request = mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":null,"matchQuery":null,"responseHeaders":null}
                """, HttpRuleRequest.class);

        assertThat(request.matchHeaders()).isNull();
        assertThat(request.matchQuery()).isNull();
        assertThat(request.responseHeaders()).isNull();
    }

    @Test
    void rejectsMalformedStringWithFieldNameAndReason() {
        assertThatThrownBy(() -> mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":"not-json"}
                """, HttpRuleRequest.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("matchHeaders")
                .hasMessageContaining("不是合法的 JSON 对象");
    }

    @Test
    void rejectsStringThatIsNotAJsonObject() {
        assertThatThrownBy(() -> mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":"[1,2]"}
                """, HttpRuleRequest.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("matchHeaders")
                .hasMessageContaining("必须是 JSON 对象");
    }

    @Test
    void rejectsNonScalarValuesInsideStringForm() {
        assertThatThrownBy(() -> mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":"{\\"X\\":{\\"nested\\":true}}"}
                """, HttpRuleRequest.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("X")
                .hasMessageContaining("必须是字符串");
    }

    @Test
    void rejectsStringWithTrailingTokens() {
        assertThatThrownBy(() -> mapper.readValue("""
                {"name":"pay","path":"/pay","method":"POST",
                 "matchHeaders":"{\\"X\\":\\"y\\"} trailing"}
                """, HttpRuleRequest.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("matchHeaders")
                .hasMessageContaining("不是合法的 JSON 对象");
    }

    @Test
    void publishHeadersAlsoAcceptStringForm() throws Exception {
        PublishRequest request = mapper.readValue("""
                {"content":"{}","headers":"{\\"traceId\\":\\"t-1\\"}"}
                """, PublishRequest.class);

        assertThat(request.headers()).isEqualTo(Map.of("traceId", "t-1"));
    }
}
