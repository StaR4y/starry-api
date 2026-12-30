package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The values that cross between the host and a plugin: what they refuse, what they copy, and what they keep out of a log line. */
class PluginWireTypesTest {

    @ParameterizedTest
    @ValueSource(ints = {99, 0, -1, 600, 1000})
    void aStatusThatIsNoHttpStatusIsRefused(int status) {
        assertThatThrownBy(() -> new PluginWireEvent.Head(status, Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 200, 204, 429, 503, 599})
    void everyStatusFromOneHundredToFiveNinetyNineIsAccepted(int status) {
        assertThat(new PluginWireEvent.Head(status, Map.of()).status()).isEqualTo(status);
    }

    @Test
    void aHeadHoldsACopyOfItsHeadersThatNobodyCanChange() {
        List<String> values = new ArrayList<>(List.of("a"));
        Map<String, List<String>> source = new LinkedHashMap<>();
        source.put("X-One", values);
        source.put("x-two", List.of("1", "2"));
        source.put("x-none", null);

        PluginWireEvent.Head head = new PluginWireEvent.Head(200, source);
        source.put("x-late", List.of("late"));
        values.add("b");

        assertThat(head.headers()).containsOnlyKeys("X-One", "x-two", "x-none");
        assertThat(head.headers().get("X-One")).containsExactly("a");
        assertThat(head.headers().get("x-two")).containsExactly("1", "2");
        assertThat(head.headers().get("x-none")).isEmpty();
        assertThat(head.headers().keySet()).as("in name order, as the names were written").containsExactly("x-none", "X-One", "x-two");
        assertThatThrownBy(() -> head.headers().put("x", List.of())).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> head.headers().get("x-two").add("3")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aHeadFindsAHeaderByItsNameInAnyCase() {
        PluginWireEvent.Head head = new PluginWireEvent.Head(429, Map.of("Retry-After", List.of("7"), "X-Multi", List.of("a", "b")));

        assertThat(head.headers().get("retry-after")).containsExactly("7");
        assertThat(head.headers().get("RETRY-AFTER")).containsExactly("7");
        assertThat(head.headers()).containsKey("retry-AFTER");
        assertThat(head.header("rEtRy-aFtEr")).isEqualTo("7");
        assertThat(head.header("x-multi")).as("the first value").isEqualTo("a");
        assertThat(head.headers("X-MULTI")).containsExactly("a", "b");
        assertThat(head.header("absent")).isNull();
        assertThat(head.headers("absent")).isEmpty();
        assertThat(head.header(null)).isNull();
        assertThat(head.headers(null)).isEmpty();
        assertThat(head.headers().keySet()).as("the name keeps the case it was written in").contains("Retry-After");
    }

    @Test
    void twoNamesThatDifferOnlyInCaseAreOneHeaderWithTheValuesOfBoth() {
        Map<String, List<String>> source = new LinkedHashMap<>();
        source.put("Set-Cookie", List.of("a=1"));
        source.put("set-cookie", List.of("b=2", "c=3"));

        PluginWireEvent.Head head = new PluginWireEvent.Head(200, source);

        assertThat(head.headers()).hasSize(1);
        assertThat(head.headers("SET-COOKIE")).containsExactly("a=1", "b=2", "c=3");
        assertThat(head.headers().keySet()).containsExactly("Set-Cookie");
    }

    @Test
    void aHeadTellsTheNamesOfItsHeadersAndNeverTheirValues() {
        PluginWireEvent.Head head = new PluginWireEvent.Head(200, Map.of(
            "Set-Cookie", List.of("sid=SECRET-SESSION"), "Authorization", List.of("Bearer sk-live-secret"), "Content-Type", List.of("text/plain")));

        assertThat(head.toString()).contains("200", "Set-Cookie", "Authorization", "Content-Type")
            .doesNotContain("SECRET-SESSION", "sk-live-secret", "Bearer", "text/plain");
        assertThat(new PluginWireEvent.Head(204, null).toString()).isEqualTo("Head[status=204, headers=[]]");
    }

    @Test
    void headsWithTheSameStatusAndHeadersAreEqual() {
        PluginWireEvent.Head first = new PluginWireEvent.Head(200, Map.of("Content-Type", List.of("text/plain")));
        PluginWireEvent.Head same = new PluginWireEvent.Head(200, Map.of("Content-Type", List.of("text/plain")));

        assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(first).isNotEqualTo(new PluginWireEvent.Head(201, Map.of("Content-Type", List.of("text/plain"))));
        assertThat(first).isNotEqualTo(new PluginWireEvent.Head(200, Map.of("Content-Type", List.of("text/html"))));
    }

    @Test
    void headsThatDifferOnlyInTheCaseOfTheirHeaderNamesAreEqualAndHaveTheSameHashCode() {
        PluginWireEvent.Head written = new PluginWireEvent.Head(200,
            Map.of("Content-Type", List.of("text/plain"), "X-Multi", List.of("a", "b"), "RETRY-AFTER", List.of("7")));
        PluginWireEvent.Head lowered = new PluginWireEvent.Head(200,
            Map.of("content-type", List.of("text/plain"), "x-multi", List.of("a", "b"), "retry-after", List.of("7")));

        assertThat(written).isEqualTo(lowered);
        assertThat(lowered).isEqualTo(written);
        assertThat(written.hashCode()).as("what is equal has one hash code").isEqualTo(lowered.hashCode());
        assertThat(new java.util.HashSet<>(List.of(written))).as("so a set finds one by the other").contains(lowered);
        assertThat(written).isNotEqualTo(new PluginWireEvent.Head(200,
            Map.of("content-type", List.of("text/plain"), "x-multi", List.of("b", "a"), "retry-after", List.of("7"))));
        assertThat(written).isNotEqualTo(new PluginWireEvent.Head(200, Map.of("content-type", List.of("text/plain"))));
        assertThat(new PluginWireEvent.Head(200, null)).isEqualTo(new PluginWireEvent.Head(200, Map.of())).hasSameHashCodeAs(new PluginWireEvent.Head(200, Map.of()));
        assertThat(written).isNotEqualTo(null).isNotEqualTo("Head");
    }

    @Test
    void aHeadWithoutHeadersHasEmptyOnes() {
        assertThat(new PluginWireEvent.Head(200, null).headers()).isEmpty();
        assertThat(new PluginWireEvent.Head(200, Map.of()).headers()).isEmpty();
    }

    @Test
    void aDataChunkIsCopiedOnTheWayInAndOnTheWayOut() {
        byte[] bytes = "chunk".getBytes(StandardCharsets.UTF_8);
        PluginWireEvent.Data data = new PluginWireEvent.Data(bytes);

        bytes[0] = 'X';
        byte[] read = data.bytes();
        read[1] = 'Y';

        assertThat(new String(data.bytes(), StandardCharsets.UTF_8)).isEqualTo("chunk");
        assertThat(data.bytes()).isNotSameAs(data.bytes());
        assertThatThrownBy(() -> new PluginWireEvent.Data(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void dataChunksAreEqualByTheirBytesAndTellOnlyTheirLength() {
        PluginWireEvent.Data first = new PluginWireEvent.Data("secret-token".getBytes(StandardCharsets.UTF_8));
        PluginWireEvent.Data same = new PluginWireEvent.Data("secret-token".getBytes(StandardCharsets.UTF_8));

        assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(first).isNotEqualTo(new PluginWireEvent.Data("other".getBytes(StandardCharsets.UTF_8)));
        assertThat(first.toString()).isEqualTo("Data[length=12]").doesNotContain("secret");
    }

    @Test
    void aRequestToAPluginHasLowerCaseHeaderNamesMergedAndTheDefaultsOfAGet() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Authorization", List.of("Bearer abc"));
        headers.put("X-Many", List.of("1"));
        headers.put("x-many", List.of("2", "3"));
        headers.put("X-Dropped", null);

        PluginUpstreamRequest request = new PluginUpstreamRequest("wb-1", "get", null, null, headers, null);

        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/");
        assertThat(request.query()).isNull();
        assertThat(request.body()).isEmpty();
        assertThat(request.headers()).containsOnlyKeys("authorization", "x-many");
        assertThat(request.headers().get("x-many")).containsExactly("1", "2", "3");
        assertThatThrownBy(() -> request.headers().put("x", List.of())).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new PluginUpstreamRequest(null, "GET", "/", null, Map.of(), null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void theBodyOfARequestToAPluginIsCopiedBothWays() {
        byte[] body = "{\"model\":\"m\"}".getBytes(StandardCharsets.UTF_8);
        PluginUpstreamRequest request = new PluginUpstreamRequest("wb-1", "POST", "/v1/chat/completions", "a=b", Map.of(), body);

        body[0] = 'X';
        request.body()[1] = 'Y';

        assertThat(new String(request.body(), StandardCharsets.UTF_8)).isEqualTo("{\"model\":\"m\"}");
        assertThat(request).isEqualTo(new PluginUpstreamRequest("wb-1", "post", "/v1/chat/completions", "a=b", Map.of(),
            "{\"model\":\"m\"}".getBytes(StandardCharsets.UTF_8)));
        assertThat(request).isNotEqualTo(new PluginUpstreamRequest("wb-1", "POST", "/v1/chat/completions", "a=b", Map.of(), new byte[0]));
    }

    @Test
    void aRequestToAPluginNeverPutsItsCredentialOrItsPromptInALogLine() {
        PluginUpstreamRequest request = new PluginUpstreamRequest("wb-1", "POST", "/v1/chat/completions", null,
            Map.of("Authorization", List.of("Bearer sk-live-secret")), "my private prompt".getBytes(StandardCharsets.UTF_8));

        assertThat(request.toString()).contains("wb-1", "/v1/chat/completions", "bodyLength=17")
            .doesNotContain("sk-live-secret", "Bearer", "private");
    }

    @Test
    void aRequestForTheHostToSendIsCopiedDefaultsToAGetAndKeepsItsCredentialsOutOfALogLine() {
        UUID channel = UUID.randomUUID();
        byte[] body = "prompt".getBytes(StandardCharsets.UTF_8);
        PluginEgressRequest request = new PluginEgressRequest(null, channel, "post", URI.create("https://api.example.com/v1/x"),
            Map.of("Authorization", List.of("Bearer sk-live-secret")), body);

        body[0] = 'X';

        assertThat(request.method()).isEqualTo("POST");
        assertThat(new String(request.body(), StandardCharsets.UTF_8)).isEqualTo("prompt");
        assertThat(request.toString()).contains("api.example.com", channel.toString(), "bodyLength=6")
            .doesNotContain("sk-live-secret", "prompt", "/v1/x");
        PluginEgressRequest bare = new PluginEgressRequest("wb-1", null, null, URI.create("http://example.com/"), null, null);
        assertThat(bare.method()).isEqualTo("GET");
        assertThat(bare.headers()).isEmpty();
        assertThat(bare.body()).isEmpty();
        assertThatThrownBy(() -> new PluginEgressRequest(null, null, "GET", null, null, null)).isInstanceOf(NullPointerException.class);
    }
}
