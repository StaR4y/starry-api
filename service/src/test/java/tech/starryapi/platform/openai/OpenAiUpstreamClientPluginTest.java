package tech.starryapi.platform.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.AccountTokenRefreshService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.config.ProductionWebClients;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.platform.core.PlatformCompletionResult;
import tech.starryapi.platform.upstream.UpstreamException;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.plugin.PluginUpstreamTransport;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The upstream clients with an account a plugin serves: the plugin is asked where an upstream would be, for the model as
 * routing named it, with the credential the host holds for the account, and its answer is read as any upstream's.
 */
@Timeout(60)
class OpenAiUpstreamClientPluginTest {

    private static final String CHAT_ANSWER = """
        {"choices":[{"message":{"content":"OK from the plugin","reasoning_content":"thought"}}],
         "usage":{"prompt_tokens":11,"completion_tokens":3}}
        """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final List<PluginUpstreamRequest> received = new CopyOnWriteArrayList<>();
    private final WebClient webClient = ProductionWebClients.builder()
        .filter(new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofSeconds(30)).filter()).build();
    private final OpenAiUpstreamClient client =
        new OpenAiUpstreamClient(objectMapper, webClient, mock(AccountTokenRefreshService.class));
    private final OpenAiAccountTestClient testClient =
        new OpenAiAccountTestClient(objectMapper, webClient, mock(AccountTokenRefreshService.class));

    private void serve(Function<PluginUpstreamRequest, Flux<PluginWireEvent>> behaviour) {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                received.add(request);
                return behaviour.apply(request);
            }
        });
    }

    private static Flux<PluginWireEvent> answer(int status, String body, String... headerPairs) {
        java.util.Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        headers.put("content-type", List.of("application/json"));
        for (int index = 0; index < headerPairs.length; index += 2) {
            headers.put(headerPairs[index], List.of(headerPairs[index + 1]));
        }
        return Flux.just(new PluginWireEvent.Head(status, headers),
            new PluginWireEvent.Data(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static ProxyAccountEntity pluginAccount() {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId("wb-42");
        account.setProvider("WorkBuddy");
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setBaseUrl("plugin://workbuddy/wb-42/v1");
        account.setAccessToken("0123456789abcdef0123456789abcdef");
        account.setEnabled(true);
        return account;
    }

    private JsonNode chatRequest(String model) throws Exception {
        return objectMapper.readTree("{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":50}");
    }

    @Test
    void aChatRequestReachesThePluginAtTheChatPathOfItsAccountWithTheModelAsRoutingNamedIt() throws Exception {
        serve(request -> answer(200, CHAT_ANSWER));

        PlatformCompletionResult result = client.complete(pluginAccount(), chatRequest("workbuddy-glm-5.2"), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));

        assertThat(received).hasSize(1);
        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.accountId()).isEqualTo("wb-42");
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).as("/v1 once").isEqualTo("/v1/chat/completions");
        assertThat(request.query()).isNull();
        assertThat(request.headers().get("authorization")).containsExactly("Bearer 0123456789abcdef0123456789abcdef");
        assertThat(request.headers().get("content-type")).singleElement().asString().startsWith("application/json");
        JsonNode body = objectMapper.readTree(request.body());
        assertThat(body.path("model").asString("")).as("no openai/ in front of it").isEqualTo("workbuddy-glm-5.2");
        assertThat(body.path("stream").asBoolean(true)).as("the host reads one answer").isFalse();
        assertThat(body.path("messages").path(0).path("content").asString("")).isEqualTo("hi");
        assertThat(result.content()).isEqualTo("OK from the plugin");
        assertThat(result.reasoningContent()).isEqualTo("thought");
        assertThat(result.usage().inputTokens()).isEqualTo(11);
        assertThat(result.usage().outputTokens()).isEqualTo(3);
    }

    @Test
    void theModelIsNeverCaseFoldedOrPrefixedBecauseThePluginKnowsItsOwnNames() throws Exception {
        serve(request -> answer(200, CHAT_ANSWER));

        for (String model : List.of("WorkBuddy-GLM-5.2", "glm-5.2", "openai/glm-5.2", "  workbuddy-kimi-k2  ")) {
            client.complete(pluginAccount(), chatRequest("ignored"), model).block(Duration.ofSeconds(30));
        }

        assertThat(received).extracting(request -> objectMapper.readTree(request.body()).path("model").asString(""))
            .containsExactly("WorkBuddy-GLM-5.2", "glm-5.2", "openai/glm-5.2", "workbuddy-kimi-k2");
    }

    @Test
    void anAnswerThatSaysTheModelIsUnknownIsNotAskedAgainWithTheOtherSpelling() throws Exception {
        serve(request -> answer(404, "{\"error\":{\"code\":\"model_not_found\",\"message\":\"model does not exist\"}}"));

        // A model written with openai/ in front would be retried without it against a relay; a plugin is asked once.
        assertThatThrownBy(() -> client.complete(pluginAccount(), chatRequest("m"), "openai/workbuddy-x").block(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(UpstreamException.class, error -> assertThat(error.getStatusCode()).isEqualTo(404));

        assertThat(received).hasSize(1);
        assertThat(objectMapper.readTree(received.getFirst().body()).path("model").asString("")).isEqualTo("openai/workbuddy-x");
    }

    @Test
    void anErrorStatusOfThePluginIsAnUpstreamErrorWithItsRetryAfter() throws Exception {
        serve(request -> answer(429, "{\"error\":{\"message\":\"slow down\"}}", "retry-after", "12"));

        assertThatThrownBy(() -> client.complete(pluginAccount(), chatRequest("m"), "workbuddy-x").block(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(UpstreamException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(429);
                assertThat(error.isRecoverable()).isTrue();
            });
    }

    @Test
    void aPluginThatIsNotRunningFailsTheCallBeforeAnythingWasSentSoTheRequestMayGoToAnotherAccount() throws Exception {
        Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
            () -> client.complete(pluginAccount(), chatRequest("m"), "workbuddy-x").block(Duration.ofSeconds(30)));

        EgressException egress = EgressException.find(failure);
        assertThat(egress).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
    }

    @Test
    void anAccountTestAsksThePluginForTheBareModelIdTheCatalogGivesAtTheSamePath() throws Exception {
        serve(request -> answer(200, CHAT_ANSWER));

        PlatformCompletionResult result = testClient.test(pluginAccount(), "glm-5.2", "ping").block(Duration.ofSeconds(30));

        assertThat(result.content()).isEqualTo("OK from the plugin");
        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.accountId()).isEqualTo("wb-42");
        JsonNode body = objectMapper.readTree(request.body());
        assertThat(body.path("model").asString("")).isEqualTo("glm-5.2");
        assertThat(body.path("max_tokens").asInt()).isEqualTo(24);
        assertThat(body.path("stream").asBoolean(true)).isFalse();
        assertThat(body.path("messages").path(0).path("content").asString("")).isEqualTo("ping");
    }

    @Test
    void aTestOfAModelThatTakesMaxCompletionTokensSaysSoToThePlugin() throws Exception {
        serve(request -> answer(200, CHAT_ANSWER));

        testClient.test(pluginAccount(), "gpt-5.2", "ping").block(Duration.ofSeconds(30));

        JsonNode body = objectMapper.readTree(received.getFirst().body());
        assertThat(body.has("max_completion_tokens")).isTrue();
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    void anAccountThatIsNotAPluginsStillGetsTheOpenAiPrefix() throws Exception {
        // The same client with the plugin transport in the chain: HTTP accounts never enter the plugin transport.
        // Generic OpenAI-compatible relays still prefix OpenAI models, while custom-vendor HTTP accounts keep their own model ID.
        AtomicReference<String> model = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            model.set(objectMapper.readTree(exchange.getRequestBody().readAllBytes()).path("model").asString(""));
            byte[] answer = CHAT_ANSWER.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        try {
            String httpBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProxyAccountEntity genericRelay = pluginAccount();
            genericRelay.setProvider(AccountPlatforms.OPENAI_COMPATIBLE_PROVIDER);
            genericRelay.setBaseUrl(httpBaseUrl);
            ProxyAccountEntity customVendorHttp = pluginAccount();
            customVendorHttp.setBaseUrl(httpBaseUrl);
            serve(request -> answer(200, CHAT_ANSWER));

            client.complete(genericRelay, chatRequest("gpt-5.4"), "gpt-5.4").block(Duration.ofSeconds(30));
            assertThat(model.get()).isEqualTo("openai/gpt-5.4");

            client.complete(customVendorHttp, chatRequest("m"), "workbuddy-x").block(Duration.ofSeconds(30));
            assertThat(model.get()).isEqualTo("workbuddy-x");
            assertThat(received).as("the plugin was not asked").isEmpty();
        } finally {
            server.stop(0);
        }
    }
}
