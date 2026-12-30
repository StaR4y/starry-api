package tech.starryapi.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.config.ProductionWebClients;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.platform.anthropic.AnthropicUpstreamClient;
import tech.starryapi.platform.kiro.KiroPayloadFactory;
import tech.starryapi.platform.kiro.KiroUpstreamClient;
import tech.starryapi.platform.openai.OpenAiAccountTestClient;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.plugin.PluginUpstreamTransport;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * An account a plugin serves is tested as the custom-vendor account it is: with the id the catalog gives its vendor's first
 * model upstream, and the call goes to the plugin like any request of the account does.
 */
@Timeout(60)
class AccountTestServicePluginTest {

    private static final String ANSWER = "{\"choices\":[{\"message\":{\"content\":\"OK\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final List<PluginUpstreamRequest> received = new CopyOnWriteArrayList<>();
    private final ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
    private final AccountPoolService pool = mock(AccountPoolService.class);
    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final ProxyAccountEntity account = pluginAccount();

    private static ProxyAccountEntity pluginAccount() {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId("wb-1");
        account.setEmail("wb-1");
        account.setProvider("WorkBuddy");
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setBaseUrl("plugin://workbuddy/wb-1/v1");
        account.setAccessToken("0123456789abcdef0123456789abcdef");
        account.setEnabled(true);
        return account;
    }

    private void plugin(int status, String body) {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                received.add(request);
                return Flux.just(new PluginWireEvent.Head(status, Map.of("content-type", List.of("application/json"))),
                    new PluginWireEvent.Data(body.getBytes(StandardCharsets.UTF_8)));
            }
        });
    }

    private AccountTestService service() {
        catalog.applyCustomizations(List.of(
            new ModelCatalogCustomization("workbuddy-glm-5.2", "GLM 5.2", null, "WorkBuddy", "GLM", "glm-5.2",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 128000, "model", true, null),
            new ModelCatalogCustomization("workbuddy-kimi-k2", "Kimi K2", null, "WorkBuddy", "Kimi", "kimi-k2",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 128000, "model", true, null)));
        when(repository.findAll()).thenReturn(Flux.just(account));
        WebClient webClient = ProductionWebClients.builder()
            .filter(new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofSeconds(30)).filter()).build();
        return new AccountTestService(
            objectMapper,
            repository,
            pool,
            new KiroPayloadFactory(objectMapper, catalog),
            mock(KiroUpstreamClient.class),
            new OpenAiAccountTestClient(objectMapper, webClient, mock(AccountTokenRefreshService.class)),
            mock(AnthropicUpstreamClient.class),
            catalog);
    }

    @Test
    void anAccountThePluginServesIsTestedByTheVendorsFirstModelUnderItsUpstreamIdAndTheCallIsTheirs() throws Exception {
        plugin(200, ANSWER);
        when(pool.recordTestSuccess(eq("wb-1"), anyLong(), anyBoolean())).thenReturn(Mono.empty());

        AccountDtos.TestAccountsResponse response = service()
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true)).block(Duration.ofSeconds(30));

        assertThat(response.items()).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo("SUCCESS");
            assertThat(item.model()).as("the bare id of the catalog's target, which the plugin must accept").isEqualTo("glm-5.2");
        });
        verify(pool).recordTestSuccess("wb-1", 7L, true);
        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.accountId()).isEqualTo("wb-1");
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.headers().get("authorization")).containsExactly("Bearer 0123456789abcdef0123456789abcdef");
        JsonNode body = objectMapper.readTree(request.body());
        assertThat(body.path("model").asString("")).isEqualTo("glm-5.2");
        assertThat(body.path("messages").path(0).path("content").asString("")).isEqualTo("ping");
    }

    @Test
    void aModelNamedInTheTestRequestIsPassedAsWritten() throws Exception {
        plugin(200, ANSWER);
        when(pool.recordTestSuccess(eq("wb-1"), anyLong(), anyBoolean())).thenReturn(Mono.empty());

        service().test(new AccountDtos.TestAccountsRequest(null, true, "kimi-k2", "ping", 1, true)).block(Duration.ofSeconds(30));

        assertThat(objectMapper.readTree(received.getFirst().body()).path("model").asString("")).isEqualTo("kimi-k2");
    }

    @Test
    void aPluginThatIsNotRunningFailsTheTestWithAFixedTextAndTheAccountsHealthIsLeftAlone() {
        AccountDtos.TestAccountsResponse response = service()
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true)).block(Duration.ofSeconds(30));

        assertThat(response.items()).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo("FAILED");
            assertThat(item.message()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE.message());
        });
        verify(pool, never()).recordTestFailure(anyString(), any(), any(), anyString(), anyBoolean());
        verify(pool, never()).recordTestSuccess(anyString(), anyLong(), anyBoolean());
        assertThat(new ArrayList<>(received)).isEmpty();
    }

    @Test
    void whatThePluginAnswersWithIsJudgedLikeAnyUpstreamsAnswer() {
        plugin(401, "{\"error\":{\"message\":\"login again\"}}");
        when(pool.recordTestFailure(anyString(), any(), any(), anyString(), anyBoolean())).thenReturn(Mono.empty());

        AccountDtos.TestAccountsResponse response = service()
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true)).block(Duration.ofSeconds(30));

        assertThat(response.items()).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo("FAILED");
            assertThat(item.statusCode()).isEqualTo(401);
        });
        verify(pool).recordTestFailure(eq("wb-1"), any(), eq(401), anyString(), eq(true));
    }
}
