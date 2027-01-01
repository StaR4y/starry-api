package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.JacksonConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class ProxyRequestShaperTest {

    private final ObjectMapper mapper = JacksonConfig.newMapper();

    @Test
    void anthropicMessagesBecomeOpenAiChatFields() {
        ObjectNode request = mapper.createObjectNode();
        request.put("model", "claude-sonnet-4.5");
        request.putArray("stop_sequences").add("END");
        request.put("top_k", 20);
        request.putObject("metadata").put("user_id", "u1");
        request.putObject("thinking").put("type", "enabled");

        ObjectNode shaped = (ObjectNode) ProxyRequestShaper.openAiChatFromAnthropicMessages(request, false);

        assertThat(shaped.path("stop").get(0).asString()).isEqualTo("END");
        assertThat(shaped.has("stop_sequences")).isFalse();
        assertThat(shaped.has("top_k")).isFalse();
        assertThat(shaped.has("metadata")).isFalse();
        assertThat(shaped.has("thinking")).isFalse();
        assertThat(request.has("stop_sequences")).isTrue();
    }

    @Test
    void deepSeekKeepsThinkingAndNormalizesItsType() {
        ObjectNode request = mapper.createObjectNode();
        request.putObject("thinking").put("type", "DISABLED");

        ObjectNode shaped = (ObjectNode) ProxyRequestShaper.openAiChatFromAnthropicMessages(request, true);

        assertThat(shaped.path("thinking").path("type").asString()).isEqualTo("disabled");
    }

    @Test
    void fastModeWritesPriorityAndDropsClientFlags() {
        ObjectNode request = mapper.createObjectNode();
        request.put("fast", true);
        request.put("serviceTier", "fast");

        ObjectNode shaped = (ObjectNode) ProxyRequestShaper.openAiFastRequest(request);

        assertThat(shaped.path("service_tier").asString()).isEqualTo("priority");
        assertThat(shaped.has("serviceTier")).isFalse();
        assertThat(shaped.has("fast")).isFalse();
    }

    @Test
    void deepSeekRequestDropsFastModeFields() {
        ObjectNode request = mapper.createObjectNode();
        request.put("service_tier", "priority");
        request.put("fast_mode", true);

        ObjectNode shaped = (ObjectNode) ProxyRequestShaper.deepSeekRequest(request);

        assertThat(shaped.has("service_tier")).isFalse();
        assertThat(shaped.has("fast_mode")).isFalse();
    }

    @Test
    void missingOutputLimitUsesTheFallback() {
        ObjectNode request = mapper.createObjectNode();
        request.put("model", "gpt-5.4");

        ObjectNode bounded = (ObjectNode) ProxyRequestShaper.boundedBillingRequest(request, false);

        assertThat(bounded.path("max_tokens").asLong()).isEqualTo(4096L);
    }

    @Test
    void invalidOutputLimitIsRejected() {
        ObjectNode request = mapper.createObjectNode();
        request.put("max_tokens", 0);

        assertThatThrownBy(() -> ProxyRequestShaper.boundedBillingRequest(request, false))
            .isInstanceOf(ApiException.class)
            .extracting(error -> ((ApiException) error).getCode())
            .isEqualTo("MAX_OUTPUT_TOKENS_INVALID");
    }

    @Test
    void fastSuffixIsStrippedOnlyForOpenAiFastModels() {
        assertThat(ProxyRequestShaper.upstreamModelFor("starry/gpt-5.4-fast", true)).isEqualTo("gpt-5.4");
        assertThat(ProxyRequestShaper.isFastRequested(mapper.createObjectNode(), "gpt-5.4-fast", "gpt-5.4-fast")).isTrue();
    }
}
