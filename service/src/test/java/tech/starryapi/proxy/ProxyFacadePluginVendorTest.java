package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountAutoSuspendService;
import tech.starryapi.account.AccountDtos;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.AccountPoolRequestContext;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.AccountSettingsService;
import tech.starryapi.account.DisabledAccountScheduledTestService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.apikey.ApiKeyPrincipal;
import tech.starryapi.apikey.ApiKeyService;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.model.ModelMappingService;
import tech.starryapi.model.ModelPricingService;
import tech.starryapi.payment.PaymentSettingsService;
import tech.starryapi.payment.PaymentSettingsService.PaymentConfig;
import tech.starryapi.platform.anthropic.AnthropicRequestAdapter;
import tech.starryapi.platform.anthropic.AnthropicResponseFactory;
import tech.starryapi.platform.anthropic.AnthropicUpstreamClient;
import tech.starryapi.platform.core.PlatformCompletionResult;
import tech.starryapi.platform.core.PlatformUsage;
import tech.starryapi.platform.gemini.GeminiRequestAdapter;
import tech.starryapi.platform.gemini.GeminiResponseFactory;
import tech.starryapi.platform.kiro.KiroPayloadFactory;
import tech.starryapi.platform.kiro.KiroUpstreamClient;
import tech.starryapi.platform.openai.OpenAiRequestAdapter;
import tech.starryapi.platform.openai.OpenAiResponseOwnerStore;
import tech.starryapi.platform.openai.OpenAiResponseFactory;
import tech.starryapi.platform.openai.OpenAiResponseStateStore;
import tech.starryapi.platform.openai.OpenAiUpstreamClient;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.stats.StatsService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Models a plugin serves, through the four endpoints: the route, the pool, and the call are the plugin's whichever way the
 * request came in, and nothing about any other model changes while a plugin is registered (nor while none is).
 */
@SuppressWarnings("unchecked")
class ProxyFacadePluginVendorTest {

    private static final String MODEL = "workbuddy-glm-5.2";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ApiKeyService apiKeyService = mock(ApiKeyService.class);
    private final AccountPoolService pool = mock(AccountPoolService.class);
    private final ModelMappingService mapping = mock(ModelMappingService.class);
    private final RateLimiterService limiter = mock(RateLimiterService.class);
    private final KiroUpstreamClient kiro = mock(KiroUpstreamClient.class);
    private final AnthropicUpstreamClient anthropic = mock(AnthropicUpstreamClient.class);
    private final OpenAiUpstreamClient openAi = mock(OpenAiUpstreamClient.class);
    private final StatsService stats = mock(StatsService.class);
    private final DisabledAccountScheduledTestService retest = mock(DisabledAccountScheduledTestService.class);
    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final ProxyAccountEntity pluginAccount = pluginAccount("wb-1");

    // ---- fixtures ----

    private static ModelCatalogCustomization customModel(String id, String provider, String family) {
        return new ModelCatalogCustomization(id, id, null, provider, family, id, "OPENAI_CHAT_COMPLETIONS",
            "/v1/chat/completions", 128000, provider + " model", true, null);
    }

    /** The custom models of the catalog these tests route in. */
    private static List<ModelCatalogCustomization> workBuddyCatalog() {
        return List.of(
            customModel(MODEL, "WorkBuddy", "GLM"),
            customModel("workbuddy-claude-4", "WorkBuddy", "Claude"),
            customModel("workbuddy-gpt-5.1-codex", "WorkBuddy", "GPT"),
            customModel("workbuddy-deepseek-v3.1", "WorkBuddy", "DeepSeek"),
            customModel("workbuddy-o3", "WorkBuddy", "GPT"),
            // Ids with the compact id of a built-in model (the built-in is listed first) and of another vendor's model.
            customModel("workbuddy-claude-sonnet-4.5", "WorkBuddy", "Claude"),
            customModel("workbuddy/claude-sonnet-4.5", "WorkBuddy", "Claude"),
            customModel("workbuddy-kimi-k2", "WorkBuddy", "Kimi"),
            customModel("workbuddy_kimi_k2", "OpenRouter", "Kimi"),
            customModel("or-kimi", "OpenRouter", "Kimi"));
    }

    /** What a test makes of the custom models before {@link #facade(AccountPoolService, boolean)} applies them to the catalog. */
    private java.util.function.UnaryOperator<List<ModelCatalogCustomization>> catalogEdit = models -> models;

    private static java.util.function.UnaryOperator<List<ModelCatalogCustomization>> switchedOff(String id) {
        return models -> models.stream().map(model -> !model.id().equals(id) ? model : new ModelCatalogCustomization(model.id(), model.name(),
            model.icon(), model.provider(), model.family(), model.targetModelId(), model.requestFormat(), model.endpoint(), model.contextWindow(),
            model.description(), false, model.badgeColor())).toList();
    }

    private static java.util.function.UnaryOperator<List<ModelCatalogCustomization>> without(String id) {
        return models -> models.stream().filter(model -> !model.id().equals(id)).toList();
    }

    private static ProxyAccountEntity pluginAccount(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("WorkBuddy");
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setBaseUrl("plugin://workbuddy/" + accountId + "/v1");
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    private static ProxyAccountEntity relayAccount(String accountId, String provider) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setBaseUrl("https://relay.example/v1");
        account.setAccessToken("sk-relay");
        account.setEnabled(true);
        return account;
    }

    private static final PlatformCompletionResult ANSWER =
        new PlatformCompletionResult("OK", new PlatformUsage(1, 1, BigDecimal.ZERO, 0, 0, 0));

    private tech.starryapi.proxy.PluginUpstream registerPlugin() {
        return registerPlugin(null);
    }

    /** The plugin, registered declaring {@code modelPrefix} as the start of the ids of its models (null for none). */
    private tech.starryapi.proxy.PluginUpstream registerPlugin(String modelPrefix) {
        tech.starryapi.proxy.PluginUpstream upstream = new tech.starryapi.proxy.PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                return !accountId.equals("wb-refused");
            }
        };
        hub.register("workbuddy", "WorkBuddy", modelPrefix, upstream);
        return upstream;
    }

    private ProxyFacade facade() {
        return facade(pool);
    }

    private ProxyFacade facade(AccountPoolService accountPool) {
        return facade(accountPool, true);
    }

    /** {@code withRouting} false is the facade as it was before plugins: it asks nobody whose a model is. */
    private ProxyFacade facade(AccountPoolService accountPool, boolean withRouting) {
        catalog.applyCustomizations(catalogEdit.apply(workBuddyCatalog()));
        AccountSettingsService settings = mock(AccountSettingsService.class);
        when(settings.ensureGptFastModeAllowed()).thenReturn(Mono.empty());
        when(settings.routingPolicy()).thenReturn(Mono.just(new AccountDtos.RoutingPolicySettings(false, false, true, true, 2, 3, 3, 2, 2)));
        when(apiKeyService.reserveUsage(any(), anyString(), any(), anyString())).thenReturn(Mono.empty());
        when(apiKeyService.markUsageDispatched(any(), anyString())).thenReturn(Mono.empty());
        when(apiKeyService.releaseUsage(any(), anyString(), anyBoolean(), anyString())).thenReturn(Mono.empty());
        when(apiKeyService.accountUsage(any(ApiKeyPrincipal.class), anyString(), any(), anyLong(), anyLong())).thenReturn(Mono.empty());
        when(limiter.check("key-1")).thenReturn(new RateLimiterService.RateLimitResult(true, 0, 0, 0));
        when(mapping.apply(anyString(), eq("key-1"))).thenAnswer(invocation -> invocation.getArgument(0));
        when(pool.recordSuccess(anyString(), anyLong(), any(AccountPoolRequestContext.class))).thenReturn(Mono.empty());
        when(stats.log(any())).thenReturn(Mono.empty());
        ProxyFacade facade = new ProxyFacade(
            apiKeyService,
            accountPool,
            mock(AccountAutoSuspendService.class),
            settings,
            retest,
            catalog,
            mapping,
            limiter,
            new KiroPayloadFactory(objectMapper, catalog),
            kiro,
            openAi,
            new OpenAiRequestAdapter(objectMapper, catalog),
            new OpenAiResponseFactory(objectMapper),
            new OpenAiResponseStateStore(objectMapper),
            new AnthropicRequestAdapter(objectMapper, catalog),
            new AnthropicResponseFactory(objectMapper),
            anthropic,
            new GeminiRequestAdapter(objectMapper),
            new GeminiResponseFactory(objectMapper),
            paymentSettings(),
            pricing(),
            stats);
        if (withRouting) {
            PluginVendorRouting routing = new PluginVendorRouting(catalog, hub);
            routing.useAccountPool(accountPool);
            ReflectionTestUtils.setField(facade, "pluginVendors", routing);
        }
        return facade;
    }

    private PaymentSettingsService paymentSettings() {
        PaymentSettingsService service = mock(PaymentSettingsService.class);
        when(service.config()).thenReturn(Mono.just(new PaymentConfig(false, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, 30, 3,
            List.of("alipay", "wxpay"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, "", "", "", "", "", "", "", "popup", false,
            new BigDecimal("0.10"), 10, null, null)));
        return service;
    }

    private ModelPricingService pricing() {
        ModelPricingService service = mock(ModelPricingService.class);
        when(service.billingQuote(anyString(), anyBoolean(), any())).thenAnswer(invocation -> Mono.just(
            new tech.starryapi.model.BillingQuote(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)));
        when(service.cost(any(), any(), anyBoolean(), any())).thenAnswer(invocation -> {
            PlatformUsage usage = invocation.getArgument(1);
            return Mono.just(BigDecimal.valueOf(usage.totalTokens()).setScale(6, RoundingMode.HALF_UP));
        });
        return service;
    }

    private MockServerWebExchange exchange(String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post(path));
        when(apiKeyService.authenticate(exchange))
            .thenReturn(Mono.just(new ApiKeyPrincipal("key-1", "test", null, BigDecimal.ZERO)));
        return exchange;
    }

    private void pluginPoolServes(ProxyAccountEntity account) {
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.just(account));
        when(openAi.complete(eq(account), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
    }

    private AccountPoolRequestContext verifyPluginPoolWasAsked(String vendor, String model) {
        ArgumentCaptor<AccountPoolRequestContext> context = ArgumentCaptor.forClass(AccountPoolRequestContext.class);
        verify(pool).selectPluginVendorAccountForPool(eq(vendor), eq(model), anyString(), any(), context.capture());
        verify(pool, never()).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectOpenAiCompatibleAccountForPool(anyString(), any(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectKiroAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectOpenAiAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        return context.getValue();
    }

    // ---- the four endpoints ----

    @Test
    void chatCompletionsOfAPluginModelAreServedByThePluginsAccounts() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        JsonNode request = objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        ResponseEntity<?> response = facade().chat(request, exchange("/v1/chat/completions")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        AccountPoolRequestContext context = verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        assertThat(context.requestedModel()).isEqualTo(MODEL);
        assertThat(context.upstreamModel()).isEqualTo(MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(openAi, never()).completeResponses(any(), any(), any());
    }

    @Test
    void theVendorAndTheModelAreMatchedByTheCatalogWithoutRegardToCaseOrTheGatewaysPrefix() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);

        facade().chat(objectMapper.readTree("{\"model\":\"starry/WorkBuddy-GLM-5.2\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block();

        verifyPluginPoolWasAsked("WorkBuddy", "WorkBuddy-GLM-5.2");
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq("WorkBuddy-GLM-5.2"));
    }

    @Test
    void messagesOfAPluginModelGoToThePluginAndNotToAnthropicWhichTheEndpointOtherwiseSendsEveryModelTo() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        JsonNode request = objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"max_tokens\":50,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        ResponseEntity<?> response = facade().messages(request, exchange("/v1/messages")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((JsonNode) response.getBody()).path("type").asString("")).as("the answer is a message").isEqualTo("message");
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(anthropic, never()).complete(any(), any(), any());
    }

    @Test
    void geminiRequestsForAPluginModelGoToThePlugin() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        JsonNode request = objectMapper.readTree("{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"hi\"}]}]}");

        ResponseEntity<?> response = facade().geminiGenerateContent(MODEL, request, exchange("/v1beta/models/" + MODEL + ":generateContent")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((JsonNode) response.getBody()).has("candidates")).as("the answer is a Gemini one").isTrue();
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
    }

    @Test
    void responsesOfAPluginModelAreConvertedToChatBecauseAPluginAnswersChatCompletionsOnly() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        JsonNode request = objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"instructions\":\"be brief\",\"input\":\"hi\"}");
        ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);

        ResponseEntity<?> response = facade().responses(request, exchange("/v1/responses")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = (JsonNode) response.getBody();
        assertThat(body.path("object").asString("")).as("the answer is a Responses one").isEqualTo("response");
        assertThat(body.path("output").path(0).path("content").path(0).path("text").asString("")).isEqualTo("OK");
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), sent.capture(), eq(MODEL));
        verify(openAi, never()).completeResponses(any(), any(), any());
        JsonNode chat = sent.getValue();
        assertThat(chat.has("input")).as("it is a chat request, not a Responses one").isFalse();
        assertThat(chat.path("messages").path(0).path("role").asString("")).isEqualTo("system");
        assertThat(chat.path("messages").path(0).path("content").asString("")).isEqualTo("be brief");
        assertThat(chat.path("messages").path(1).path("role").asString("")).isEqualTo("user");
        assertThat(chat.path("messages").path(1).path("content").asString("")).isEqualTo("hi");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-gpt-5.1-codex", "workbuddy-claude-4", "workbuddy-deepseek-v3.1", "workbuddy-o3"})
    void aPluginModelWhoseNameLooksLikeAnotherVendorsIsStillTheirsOnEveryEndpoint(String model) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        ProxyFacade facade = facade();
        JsonNode chat = objectMapper.readTree("{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        JsonNode responses = objectMapper.readTree("{\"model\":\"" + model + "\",\"input\":\"hi\"}");
        JsonNode messages = objectMapper.readTree("{\"model\":\"" + model + "\",\"max_tokens\":50,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        facade.chat(chat, exchange("/v1/chat/completions")).block();
        facade.responses(responses, exchange("/v1/responses")).block();
        facade.messages(messages, exchange("/v1/messages")).block();

        verify(pool, org.mockito.Mockito.times(3)).selectPluginVendorAccountForPool(eq("WorkBuddy"), eq(model), anyString(), any(), any(AccountPoolRequestContext.class));
        verify(openAi, org.mockito.Mockito.times(3)).complete(eq(pluginAccount), any(JsonNode.class), eq(model));
        verify(openAi, never()).completeResponses(any(), any(), any());
        verify(pool, never()).selectCodexOpenAiAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectDeepSeekOpenAiAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectOpenAiAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectKiroAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
    }

    @Test
    void theOwnerOfAChainThatBeganOnAnotherModelIsNotAskedToServeAPluginModel() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        OpenAiResponseOwnerStore owners = mock(OpenAiResponseOwnerStore.class);
        when(owners.findOwner("resp_old")).thenReturn(Mono.just("openai-main"));
        when(owners.remember(anyString(), anyString())).thenReturn(Mono.empty());
        ProxyFacade facade = facade();
        ReflectionTestUtils.setField(facade, "openAiResponseOwnerStore", owners);
        JsonNode request = objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"previous_response_id\":\"resp_old\",\"input\":\"continue\"}");

        ResponseEntity<?> response = facade.responses(request, exchange("/v1/responses")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(pool, never()).selectOpenAiAccountByIdForPool(anyString(), any(AccountPoolRequestContext.class));
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        // A plugin keeps no chain: its account is not stored as the owner of the new one (the next turn of any model would be
        // sent to it), and the history is replayed from this node.
        verify(owners, never()).remember(anyString(), anyString());
    }

    @Test
    void theOwnerOfAChainStillServesTheModelsOfAnyOtherVendorWhilePluginsAreRegistered() throws Exception {
        registerPlugin();
        ProxyAccountEntity owner = relayAccount("openai-main", "OpenAI");
        owner.setBaseUrl(null);
        when(pool.selectOpenAiAccountByIdForPool(eq("openai-main"), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(owner));
        when(openAi.completeResponses(eq(owner), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        OpenAiResponseOwnerStore owners = mock(OpenAiResponseOwnerStore.class);
        when(owners.findOwner("resp_old")).thenReturn(Mono.just("openai-main"));
        when(owners.remember(anyString(), anyString())).thenReturn(Mono.empty());
        ProxyFacade facade = facade();
        ReflectionTestUtils.setField(facade, "openAiResponseOwnerStore", owners);

        facade.responses(objectMapper.readTree("{\"model\":\"gpt-5.4\",\"previous_response_id\":\"resp_old\",\"input\":\"continue\"}"),
            exchange("/v1/responses")).block();

        verify(pool).selectOpenAiAccountByIdForPool(eq("openai-main"), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
    }

    @Test
    void aStreamedAnswerOfAPluginModelIsStillRenderedByTheGateway() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        JsonNode request = objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        ResponseEntity<?> response = facade().chat(request, exchange("/v1/chat/completions")).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("text/event-stream");
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
    }

    // ---- nothing else changes ----

    @Test
    void aModelOfAnotherCustomVendorIsStillServedByTheGenericCompatiblePoolWhileAPluginIsRegistered() throws Exception {
        registerPlugin();
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(relay));
        when(openAi.complete(eq(relay), any(JsonNode.class), eq("or-kimi"))).thenReturn(Mono.just(ANSWER));

        facade().chat(objectMapper.readTree("{\"model\":\"or-kimi\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block();

        verify(pool).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
        verify(openAi).complete(eq(relay), any(JsonNode.class), eq("or-kimi"));
    }

    @Test
    void aModelThatOnlyResemblesAPluginsWithoutBeingAnySpellingOfOneOfItsModelsIsNotTheirs() throws Exception {
        registerPlugin();

        // Not in the catalog, and the catalog's lenient lookup finds none for it: nothing in the host says whose it is.
        facade().chat(objectMapper.readTree("{\"model\":\"workbuddy-glm-9.9\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).onErrorResume(error -> Mono.empty()).block();

        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
    }

    @Test
    void withNoPluginEverRegisteredAndNoPluginAccountAPluginModelIsRoutedExactlyAsAnyCustomVendorModelAlwaysWas() throws Exception {
        // No registerPlugin() and no account that points at a plugin: nothing in the host has ever heard of one.
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(relay));
        when(openAi.complete(eq(relay), any(JsonNode.class), eq(MODEL))).thenReturn(Mono.just(ANSWER));

        facade().chat(objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block();

        verify(pool).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
    }

    @Test
    void messagesForAnOrdinaryModelStillGoToTheAnthropicRouteWhileAPluginIsRegistered() throws Exception {
        registerPlugin();
        ProxyAccountEntity claude = new ProxyAccountEntity();
        claude.setAccountId("anthropic-main");
        claude.setProvider(AccountPlatforms.ANTHROPIC_PROVIDER);
        claude.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        claude.setAccessToken("sk-ant");
        claude.setEnabled(true);
        when(pool.selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(claude));
        when(anthropic.complete(eq(claude), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        facade().messages(objectMapper.readTree(
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":50,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/messages")).block();

        verify(pool).selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
    }

    // ---- when the plugin cannot serve ----

    @Test
    void aPluginThatIsNotRunningFailsTheRequestAsAnUnavailableServiceAndNobodyBlamesTheAccount() throws Exception {
        registerPlugin();
        ProxyAccountEntity second = pluginAccount("wb-2");
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.just(pluginAccount), Mono.just(second), Mono.error(new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "NO_AVAILABLE_ACCOUNT", "No available WorkBuddy upstream account")));
        when(openAi.complete(any(ProxyAccountEntity.class), any(JsonNode.class), eq(MODEL)))
            .thenReturn(Mono.error(EgressException.notSent(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE, null)));

        assertThatThrownBy(() -> facade().chat(
            objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block())
            .isInstanceOfSatisfying(ApiException.class, error -> {
                assertThat(error.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(error.getCode()).isEqualTo("UPSTREAM_ERROR");
                assertThat(error.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE.message());
            });

        // It was not sent, so the other account was tried; neither is marked as failing.
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(openAi).complete(eq(second), any(JsonNode.class), eq(MODEL));
        assertThat(org.mockito.Mockito.mockingDetails(pool).getInvocations())
            .noneMatch(invocation -> invocation.getMethod().getName().equals("recordRequestFailure"));
    }

    @Test
    void aFailureOfThePluginAfterItHadTheRequestIsABadGatewayAndTheRequestIsNotSentToAnotherAccount() throws Exception {
        registerPlugin();
        ProxyAccountEntity second = pluginAccount("wb-2");
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.just(pluginAccount), Mono.just(second));
        when(openAi.complete(any(ProxyAccountEntity.class), any(JsonNode.class), eq(MODEL)))
            .thenReturn(Mono.error(EgressException.maybeSent(EgressFailure.PLUGIN_UPSTREAM_FAILED, new IllegalStateException("sk-secret"))));

        assertThatThrownBy(() -> facade().chat(
            objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block())
            .isInstanceOfSatisfying(ApiException.class, error -> {
                assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(error.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message()).doesNotContain("sk-secret");
            });

        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(openAi, never()).complete(eq(second), any(JsonNode.class), anyString());
    }

    @Test
    void whenNoPluginAccountIsAvailableTheRetestIsOfThePluginsAccountsOfTheVendorOnly() throws Exception {
        registerPlugin();
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.error(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_AVAILABLE_ACCOUNT", "No available WorkBuddy upstream account")));
        Instant now = Instant.now();
        ArgumentCaptor<Predicate<ProxyAccountEntity>> filter = ArgumentCaptor.forClass(Predicate.class);
        when(retest.runWhenNoAvailableAccounts(filter.capture()))
            .thenReturn(Mono.just(new AccountDtos.TestAccountsResponse(0, 0, 0, 0, now, now, List.of())));

        assertThatThrownBy(() -> facade().chat(
            objectMapper.readTree("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block())
            .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.getCode()).isEqualTo("NO_AVAILABLE_ACCOUNT"));

        Predicate<ProxyAccountEntity> retested = filter.getValue();
        assertThat(retested.test(pluginAccount("wb-7"))).isTrue();
        assertThat(retested.test(pluginAccount("wb-refused"))).as("the plugin says it does not serve the model").isFalse();
        assertThat(retested.test(relayAccount("net-1", "WorkBuddy"))).as("same vendor, reached over the network").isFalse();
        assertThat(retested.test(relayAccount("or-1", "OpenRouter"))).isFalse();
        ProxyAccountEntity otherVendor = pluginAccount("other-1");
        otherVendor.setProvider("Other");
        assertThat(retested.test(otherVendor)).isFalse();
    }

    @Test
    void theRetestOfAGenericCompatiblePoolLeavesThePluginsAccountsAlone() throws Exception {
        registerPlugin();
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.error(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_AVAILABLE_ACCOUNT", "No available OpenAI-compatible upstream account")));
        Instant now = Instant.now();
        ArgumentCaptor<Predicate<ProxyAccountEntity>> filter = ArgumentCaptor.forClass(Predicate.class);
        when(retest.runWhenNoAvailableAccounts(filter.capture()))
            .thenReturn(Mono.just(new AccountDtos.TestAccountsResponse(0, 0, 0, 0, now, now, List.of())));

        assertThatThrownBy(() -> facade().chat(
            objectMapper.readTree("{\"model\":\"or-kimi\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
            exchange("/v1/chat/completions")).block()).isInstanceOf(ApiException.class);

        Predicate<ProxyAccountEntity> retested = filter.getValue();
        assertThat(retested.test(relayAccount("or-1", "OpenRouter"))).isTrue();
        assertThat(retested.test(pluginAccount("wb-1"))).as("it is not in the pool, so a failure of the pool does not retest it").isFalse();
    }

    // ---- a plugin that is not running: its models are nobody else's ----

    private static ProxyAccountEntity anthropicKey() {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId("anthropic-1");
        account.setProvider(AccountPlatforms.ANTHROPIC_PROVIDER);
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setAccessToken("sk-ant");
        account.setEnabled(true);
        return account;
    }

    /** A real pool that holds {@code accounts}: what it selects is what the host would select, not what a mock was told to. */
    private AccountPoolService realPool(ProxyAccountEntity... accounts) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(accounts));
        AccountPoolService real = new AccountPoolService(repository, null, new ProxyProperties());
        ReflectionTestUtils.setField(real, "pluginUpstreams", hub);
        real.refreshCache().block();
        return real;
    }

    /** The accounts another route would find for a model of this name: a generic relay, and an Anthropic key for the Messages endpoint. */
    private ProxyAccountEntity[] otherAccounts(ProxyAccountEntity... more) {
        ProxyAccountEntity relay = relayAccount("relay-1", "OpenAI-compatible");
        ProxyAccountEntity claude = anthropicKey();
        when(openAi.complete(eq(relay), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        when(openAi.completeResponses(eq(relay), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        when(anthropic.complete(eq(claude), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        ProxyAccountEntity[] all = new ProxyAccountEntity[2 + more.length];
        all[0] = relay;
        all[1] = claude;
        System.arraycopy(more, 0, all, 2, more.length);
        return all;
    }

    private Mono<ResponseEntity<?>> ask(ProxyFacade facade, String entry) throws Exception {
        return ask(facade, entry, MODEL);
    }

    private Mono<ResponseEntity<?>> ask(ProxyFacade facade, String entry, String model) throws Exception {
        return switch (entry) {
            case "chat" -> facade.chat(objectMapper.readTree(
                "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"), exchange("/v1/chat/completions"));
            case "messages" -> facade.messages(objectMapper.readTree(
                "{\"model\":\"" + model + "\",\"max_tokens\":50,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
                exchange("/v1/messages"));
            case "responses" -> facade.responses(objectMapper.readTree(
                "{\"model\":\"" + model + "\",\"input\":\"hi\"}"), exchange("/v1/responses"));
            case "gemini" -> facade.geminiGenerateContent(model, objectMapper.readTree(
                "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"hi\"}]}]}"),
                exchange("/v1beta/models/" + model + ":generateContent"));
            default -> throw new IllegalArgumentException(entry);
        };
    }

    /** The 503 an empty pool gives, and no client of any kind asked: nothing reached an account, nor the network. */
    private void assertFailsClosed(ProxyFacade facade, String entry) {
        assertFailsClosed(facade, entry, MODEL);
    }

    private void assertFailsClosed(ProxyFacade facade, String entry, String model) {
        assertThatThrownBy(() -> ask(facade, entry, model).block()).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(error.getCode()).isEqualTo("NO_AVAILABLE_ACCOUNT");
            assertThat(error.getMessage()).isEqualTo("No available WorkBuddy upstream account");
        });
        verify(openAi, never()).complete(any(), any(), any());
        verify(openAi, never()).completeResponses(any(), any(), any());
        verify(anthropic, never()).complete(any(), any(), any());
        verify(kiro, never()).complete(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aPluginThatStoppedLeavesItsModelsUnservedAndNeverHandsThePromptToAnotherAccount(String entry) throws Exception {
        tech.starryapi.proxy.PluginUpstream running = registerPlugin();
        AccountPoolService real = realPool(otherAccounts(pluginAccount));
        hub.unregister(running);

        assertFailsClosed(facade(real), entry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aPluginThatWasRevokedLeavesItsModelsUnservedToo(String entry) throws Exception {
        registerPlugin();
        AccountPoolService real = realPool(otherAccounts());
        hub.revoke("workbuddy");

        assertFailsClosed(facade(real), entry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aHostRestartedWithThePluginStoppedKnowsItsModelsByItsAccountsAndServesThemToNoOtherAccount(String entry) throws Exception {
        // Nothing has been registered in this process: only an account of the pool points at the plugin.
        AccountPoolService real = realPool(otherAccounts(pluginAccount));
        assertThat(hub.hasEverRegistered()).isFalse();

        assertFailsClosed(facade(real), entry);
    }

    @Test
    void theRetestOfAModelOfAStoppedPluginTouchesNoAccountAtAll() throws Exception {
        tech.starryapi.proxy.PluginUpstream running = registerPlugin();
        ProxyAccountEntity[] accounts = otherAccounts(pluginAccount);
        AccountPoolService real = realPool(accounts);
        hub.unregister(running);
        Instant now = Instant.now();
        ArgumentCaptor<Predicate<ProxyAccountEntity>> filter = ArgumentCaptor.forClass(Predicate.class);
        when(retest.runWhenNoAvailableAccounts(filter.capture()))
            .thenReturn(Mono.just(new AccountDtos.TestAccountsResponse(0, 0, 0, 0, now, now, List.of())));

        assertFailsClosed(facade(real), "chat");

        Predicate<ProxyAccountEntity> retested = filter.getValue();
        for (ProxyAccountEntity account : accounts) {
            assertThat(retested.test(account)).as(account.getAccountId()).isFalse();
        }
        assertThat(retested.test(pluginAccount("wb-9"))).isFalse();
        assertThat(retested.test(relayAccount("net-1", "WorkBuddy"))).isFalse();
    }

    @Test
    void whereNeitherAPluginNorAnAccountOfOneIsKnownAModelOfThatNameIsServedByTheGenericPoolAsAnyCustomVendorsIs() throws Exception {
        // Same shape of id and provider, but nothing in the host has ever heard of a plugin.
        ProxyAccountEntity[] accounts = otherAccounts();
        AccountPoolService real = realPool(accounts);

        // What follows the call (settlement with no database behind the pool) fails; that the relay was asked is the point.
        ask(facade(real), "chat").onErrorResume(error -> Mono.empty()).block();

        verify(openAi).complete(eq(accounts[0]), any(JsonNode.class), eq(MODEL));
    }

    @Test
    void aPluginThatStartsAgainServesItsModelsAgain() throws Exception {
        tech.starryapi.proxy.PluginUpstream first = registerPlugin();
        hub.unregister(first);
        registerPlugin();
        pluginPoolServes(pluginAccount);

        ResponseEntity<?> response = ask(facade(), "chat").block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
    }

    @Test
    void theFacadeAsksThePoolForTheProvidersOfItsPluginAccountsWhenDecidingWhoseAModelIs() throws Exception {
        // A mocked pool says an account points at the plugin: the model is the plugin's and the plugin pool is asked, not the generic one.
        when(pool.pluginBoundProviders()).thenReturn(java.util.Set.of("workbuddy"));
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.error(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_AVAILABLE_ACCOUNT", "No available WorkBuddy upstream account")));

        assertThatThrownBy(() -> ask(facade(), "chat").block()).isInstanceOf(ApiException.class);

        verify(pool).selectPluginVendorAccountForPool(eq("WorkBuddy"), eq(MODEL), anyString(), any(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(openAi, never()).complete(any(), any(), any());
    }

    // ---- an account and a model that do not belong together never meet ----

    private static ApiException noAccount() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_AVAILABLE_ACCOUNT", "No available upstream account");
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "responses"})
    void aPluginsAccountIsNeverSentAModelThatIsNotAPluginsWhateverRoutedItThere(String entry) throws Exception {
        registerPlugin();
        // Another route hands a plugin's account to a request for the model of another vendor (a fault somewhere else).
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(pluginAccount));
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(), any(AccountPoolRequestContext.class))).thenReturn(Mono.error(noAccount()));
        when(openAi.complete(any(), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        when(openAi.completeResponses(any(), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        assertThatThrownBy(() -> ask(facade(), entry, "or-kimi").block()).isInstanceOfSatisfying(ApiException.class,
            error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verify(openAi, never()).complete(any(), any(), any());
        verify(openAi, never()).completeResponses(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "responses"})
    void aPluginsModelIsNeverSentToAnAccountThatIsNotAPluginsWhateverRoutedItThere(String entry) throws Exception {
        registerPlugin();
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        // The plugin pool hands a relay's account to a request for the plugin's model (a fault in the pool).
        when(pool.selectPluginVendorAccountForPool(anyString(), anyString(), anyString(), any(), any(AccountPoolRequestContext.class)))
            .thenReturn(Mono.just(relay), Mono.error(noAccount()));
        when(openAi.complete(any(), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));
        when(openAi.completeResponses(any(), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        assertThatThrownBy(() -> ask(facade(), entry, MODEL).block()).isInstanceOfSatisfying(ApiException.class,
            error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verify(openAi, never()).complete(any(), any(), any());
        verify(openAi, never()).completeResponses(any(), any(), any());
    }

    @Test
    void aModelAndAnAccountThatBelongTogetherMeetAsBefore() throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);

        assertThat(ask(facade(), "chat", MODEL).block().getStatusCode()).isEqualTo(HttpStatus.OK);

        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
    }

    // ---- spellings the catalog's lenient lookup takes for a plugin model ----

    private static final List<String> ENTRIES = List.of("chat", "messages", "responses", "gemini");
    /** None of them an id of the catalog (but for the case), all of them {@link #MODEL} to the facade's own catalog lookup. */
    private static final List<String> SPELLINGS = List.of("workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddy-GLM-5.2", "Workbuddy_GLM5.2");

    private static Stream<Arguments> entriesAndSpellings() {
        return ENTRIES.stream().flatMap(entry -> SPELLINGS.stream().map(spelling -> Arguments.of(entry, spelling)));
    }

    @ParameterizedTest
    @MethodSource("entriesAndSpellings")
    void aLenientSpellingOfAPluginModelIsServedByThePluginsAccountsOnEveryEndpoint(String entry, String spelling) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);

        ResponseEntity<?> response = ask(facade(), entry, spelling).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyPluginPoolWasAsked("WorkBuddy", spelling);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(spelling));
        verify(openAi, never()).completeResponses(any(), any(), any());
        verify(anthropic, never()).complete(any(), any(), any());
        verify(kiro, never()).complete(any(), any(), any());
    }

    @ParameterizedTest
    @MethodSource("entriesAndSpellings")
    void aLenientSpellingOfAModelOfAStoppedPluginFailsClosedOnEveryEndpoint(String entry, String spelling) throws Exception {
        PluginUpstream running = registerPlugin();
        AccountPoolService real = realPool(otherAccounts(pluginAccount));
        hub.unregister(running);

        assertFailsClosed(facade(real), entry, spelling);
    }

    @ParameterizedTest
    @MethodSource("entriesAndSpellings")
    void aLenientSpellingOfAModelOfAPluginRevokedFailsClosedToo(String entry, String spelling) throws Exception {
        registerPlugin();
        AccountPoolService real = realPool(otherAccounts());
        hub.revoke("workbuddy");

        assertFailsClosed(facade(real), entry, spelling);
    }

    @ParameterizedTest
    @MethodSource("entriesAndSpellings")
    void aLenientSpellingFailsClosedAfterARestartInWhichThePluginDidNotStartToo(String entry, String spelling) throws Exception {
        // Nothing has been registered in this process: only an account of the pool points at the plugin.
        AccountPoolService real = realPool(otherAccounts(pluginAccount));
        assertThat(hub.hasEverRegistered()).isFalse();

        assertFailsClosed(facade(real), entry, spelling);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aRunningPluginThatDoesNotServeASpellingEndsTheRequestInThePluginsPoolAndNeverInAGenericAccount(String entry) throws Exception {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                return MODEL.equals(model);
            }
        });
        AccountPoolService real = realPool(otherAccounts(pluginAccount));

        assertFailsClosed(facade(real), entry, "workbuddy-glm5.2");
    }

    @ParameterizedTest
    @MethodSource("entriesAndSpellings")
    void withNoPluginAtAllALenientSpellingIsRoutedExactlyAsBeforePlugins(String entry, String spelling) throws Exception {
        // Neither a registration nor an account that points at a plugin: the routing is installed and asks the catalog nothing.
        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(pool.pluginBoundProviders()).isEmpty();
        ProxyFacade withRouting = facade();
        ProxyFacade asBefore = facade(pool, false);

        List<String> before = poolMethodsCalledFor(asBefore, entry, spelling);
        List<String> now = poolMethodsCalledFor(withRouting, entry, spelling);

        assertThat(before).as("the facade as it was before plugins asked the pool for something").isNotEmpty();
        assertThat(now).isEqualTo(before);
        assertThat(now).doesNotContain("selectPluginVendorAccountForPool");
    }

    /** The selections a request makes in the pool, in order, however it ends (the pool is a mock: what follows the selection fails). */
    private List<String> poolMethodsCalledFor(ProxyFacade facade, String entry, String model) throws Exception {
        org.mockito.Mockito.clearInvocations(pool, openAi, anthropic, kiro);
        try {
            ask(facade, entry, model).onErrorResume(error -> Mono.empty()).block();
        } catch (RuntimeException error) {
            // The route's own settlement, which has no database here, may fail; what was asked of the pool is the point.
        }
        return org.mockito.Mockito.mockingDetails(pool).getInvocations().stream()
            .map(invocation -> invocation.getMethod().getName())
            .filter(name -> name.startsWith("select"))
            .toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-sonnet-4.5", "claude_sonnet_4.5", "Claude-Sonnet-4.5", "claudesonnet4.5", "starry/claude_sonnet_4.5"})
    void aSpellingOfABuiltInModelStaysOnItsOwnRouteWhilePluginsListLookAlikeIds(String model) throws Exception {
        registerPlugin();
        ProxyAccountEntity claude = anthropicKey();
        when(pool.selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(claude));
        when(anthropic.complete(eq(claude), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        ask(facade(), "messages", model).onErrorResume(error -> Mono.empty()).block();

        verify(pool).selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
        verify(openAi, never()).complete(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"or-kimi", "or_kimi", "OR-KIMI", "orkimi", "starry/or_kimi"})
    void aSpellingOfAnotherCustomVendorsModelIsServedByTheGenericCompatiblePoolWhileAPluginIsRegistered(String model) throws Exception {
        registerPlugin();
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(relay));
        when(openAi.complete(eq(relay), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        ask(facade(), "chat", model).onErrorResume(error -> Mono.empty()).block();

        verify(pool).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
        verify(openAi).complete(eq(relay), any(JsonNode.class), anyString());
    }

    @Test
    void anIdTheCatalogListsAsAnotherVendorsIsNotTheirsEvenWhenAPluginModelListedBeforeItHasTheSameCompactId() throws Exception {
        // workbuddy-kimi-k2 is the plugin's and is listed before workbuddy_kimi_k2, which is OpenRouter's: the exact id decides.
        registerPlugin();
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(relay));
        when(openAi.complete(eq(relay), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        ask(facade(), "chat", "workbuddy_kimi_k2").onErrorResume(error -> Mono.empty()).block();

        verify(pool).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
        verify(openAi).complete(eq(relay), any(JsonNode.class), eq("workbuddy_kimi_k2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-kimi-k2", "workbuddykimik2", "WorkBuddy-Kimi-K2"})
    void theExactIdAndTheCompactIdOfThePluginModelThatAnotherVendorsModelLooksLikeAreThePluginsOwn(String model) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);

        ask(facade(), "chat", model).block();

        verifyPluginPoolWasAsked("WorkBuddy", model);
    }

    // ---- a model of the plugin that the catalog does not offer: switched off, deleted, never synced, mistyped ----

    private static final List<String> NOT_RUNNING = List.of("stopped", "revoked", "accountOnly");

    private static Stream<Arguments> entriesAndNotRunning() {
        return ENTRIES.stream().flatMap(entry -> NOT_RUNNING.stream().map(state -> Arguments.of(entry, state)));
    }

    /** The ids a plugin's user may send that no provider lists, though they are the plugin's by the prefix it declared. */
    private static final List<String> UNSYNCED = List.of("workbuddy-brand-new-9", "workbuddy-glm-5.22", "WORKBUDDY-GLM-9");

    private static Stream<Arguments> entriesAndUnsyncedIds() {
        return ENTRIES.stream().flatMap(entry -> UNSYNCED.stream().map(model -> Arguments.of(entry, model)));
    }

    private static Stream<Arguments> stoppedStatesAndUnsyncedIds() {
        return ENTRIES.stream().flatMap(entry -> List.of("stopped", "revoked").stream()
            .flatMap(state -> UNSYNCED.stream().map(model -> Arguments.of(entry, state, model))));
    }

    /**
     * The plugin is not running, the way {@code state} says (it stopped, it was revoked, or the host was restarted and it did not
     * start), and the pool holds what another route would find for the model: a relay, an Anthropic key, and the plugin's account.
     */
    private AccountPoolService pluginNotRunning(String state, String modelPrefix) {
        switch (state) {
            case "stopped" -> {
                tech.starryapi.proxy.PluginUpstream running = registerPlugin(modelPrefix);
                AccountPoolService real = realPool(otherAccounts(pluginAccount));
                hub.unregister(running);
                return real;
            }
            case "revoked" -> {
                registerPlugin(modelPrefix);
                AccountPoolService real = realPool(otherAccounts(pluginAccount));
                hub.revoke("workbuddy");
                return real;
            }
            case "accountOnly" -> {
                return realPool(otherAccounts(pluginAccount));
            }
            default -> throw new IllegalArgumentException(state);
        }
    }

    private static PluginVendorRouting routingOf(ProxyFacade facade) {
        return (PluginVendorRouting) ReflectionTestUtils.getField(facade, "pluginVendors");
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aModelTheAdministratorSwitchedOffIsStillServedByThePluginOnEveryEndpoint(String entry) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        catalogEdit = switchedOff(MODEL);

        ResponseEntity<?> response = ask(facade(), entry, MODEL).block();

        assertThat(catalog.models()).extracting(tech.starryapi.model.ModelDtos.ModelSpec::id).as("not offered").doesNotContain(MODEL);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyPluginPoolWasAsked("WorkBuddy", MODEL);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(anthropic, never()).complete(any(), any(), any());
        verify(kiro, never()).complete(any(), any(), any());
    }

    @ParameterizedTest
    @MethodSource("entriesAndNotRunning")
    void aModelSwitchedOffOfAPluginThatIsNotRunningFailsClosedOnEveryEndpoint(String entry, String state) throws Exception {
        AccountPoolService real = pluginNotRunning(state, null);
        catalogEdit = switchedOff(MODEL);

        assertFailsClosed(facade(real), entry, MODEL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aModelDeletedFromTheCatalogIsStillServedByThePluginOnEveryEndpoint(String entry) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);
        ProxyFacade facade = facade();
        assertThat(ask(facade, entry, MODEL).block().getStatusCode()).as("while it is listed").isEqualTo(HttpStatus.OK);

        catalog.applyCustomizations(without(MODEL).apply(workBuddyCatalog()));
        assertThat(catalog.managedModels()).extracting(tech.starryapi.model.ModelDtos.ManagedModelResponse::id).as("gone").doesNotContain(MODEL);
        assertThat(ask(facade, entry, MODEL).block().getStatusCode()).as("and when it is not").isEqualTo(HttpStatus.OK);

        verify(pool, org.mockito.Mockito.times(2)).selectPluginVendorAccountForPool(eq("WorkBuddy"), eq(MODEL), anyString(), any(),
            any(AccountPoolRequestContext.class));
        verify(openAi, org.mockito.Mockito.times(2)).complete(eq(pluginAccount), any(JsonNode.class), eq(MODEL));
        verify(pool, never()).selectKiroAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectAnthropicAccountForPool(anyString(), any(AccountPoolRequestContext.class));
    }

    @ParameterizedTest
    @MethodSource("entriesAndNotRunning")
    void aModelDeletedFromTheCatalogOfAPluginThatIsNotRunningFailsClosedOnEveryEndpoint(String entry, String state) throws Exception {
        AccountPoolService real = pluginNotRunning(state, null);
        ProxyFacade facade = facade(real);
        // The first request the host routes after a plugin shows is when it takes note of the models the catalog lists.
        assertThat(routingOf(facade).vendorOf(MODEL)).contains("WorkBuddy");

        catalog.applyCustomizations(without(MODEL).apply(workBuddyCatalog()));

        assertFailsClosed(facade, entry, MODEL);
    }

    @ParameterizedTest
    @MethodSource("entriesAndUnsyncedIds")
    void aModelTheCatalogNeverListedThatStartsWithThePluginsPrefixIsServedByThePlugin(String entry, String model) throws Exception {
        registerPlugin("workbuddy-");
        pluginPoolServes(pluginAccount);

        ResponseEntity<?> response = ask(facade(), entry, model).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyPluginPoolWasAsked("WorkBuddy", model);
        verify(openAi).complete(eq(pluginAccount), any(JsonNode.class), eq(model));
        verify(anthropic, never()).complete(any(), any(), any());
        verify(kiro, never()).complete(any(), any(), any());
    }

    @ParameterizedTest
    @MethodSource("stoppedStatesAndUnsyncedIds")
    void aModelTheCatalogNeverListedThatStartsWithThePrefixOfAPluginThatIsNotRunningFailsClosedOnEveryEndpoint(String entry, String state,
                                                                                                              String model) throws Exception {
        AccountPoolService real = pluginNotRunning(state, "workbuddy-");

        assertFailsClosed(facade(real), entry, model);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aPluginThatDeclaredNoPrefixHasNoClaimOnAModelTheCatalogDoesNotList(String entry) throws Exception {
        registerPlugin();
        pluginPoolServes(pluginAccount);

        List<String> selections = poolMethodsCalledFor(facade(), entry, "workbuddy-brand-new-9");

        assertThat(selections).as("the route of a model nobody knows").isNotEmpty().doesNotContain("selectPluginVendorAccountForPool");
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "messages", "responses", "gemini"})
    void aPrefixThatBuiltInModelsStartWithTooClaimsNoBuiltInModelOnAnyEndpoint(String entry) throws Exception {
        registerPlugin("claude-");

        List<String> builtIn = poolMethodsCalledFor(facade(), entry, "claude-sonnet-4.5");
        List<String> spelled = poolMethodsCalledFor(facade(), entry, "Claude_Sonnet_4.5");
        List<String> unlisted = poolMethodsCalledFor(facade(), entry, "claude-never-listed-9");

        assertThat(builtIn).isNotEmpty().doesNotContain("selectPluginVendorAccountForPool");
        assertThat(spelled).isNotEmpty().doesNotContain("selectPluginVendorAccountForPool");
        assertThat(unlisted).as("what nobody lists is the declared prefix's").contains("selectPluginVendorAccountForPool");
    }

    @Test
    void aModelAnotherVendorListsThatStartsWithThePluginsPrefixIsServedByThatVendorsPool() throws Exception {
        registerPlugin("workbuddy-");
        catalogEdit = models -> {
            List<ModelCatalogCustomization> all = new java.util.ArrayList<>(models);
            all.add(customModel("workbuddy-special", "OpenRouter", "Other"));
            return all;
        };
        ProxyAccountEntity relay = relayAccount("or-1", "OpenRouter");
        when(pool.selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class))).thenReturn(Mono.just(relay));
        when(openAi.complete(eq(relay), any(JsonNode.class), anyString())).thenReturn(Mono.just(ANSWER));

        ask(facade(), "chat", "workbuddy-special").onErrorResume(error -> Mono.empty()).block();

        verify(pool).selectOpenAiCompatibleAccountForPool(anyString(), any(AccountPoolRequestContext.class));
        verify(pool, never()).selectPluginVendorAccountForPool(any(), any(), any(), any(), any());
        verify(openAi).complete(eq(relay), any(JsonNode.class), eq("workbuddy-special"));
    }
}
