package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountAutoSuspendService;
import tech.starryapi.account.AccountDtos;
import tech.starryapi.account.AccountPoolPolicyService;
import tech.starryapi.account.AccountPoolRequestContext;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.AccountSettingsService;
import tech.starryapi.account.DisabledAccountScheduledTestService;
import tech.starryapi.account.ModelPoolKeyResolver;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.account.allocation.AccountAdmissionStore;
import tech.starryapi.account.allocation.AccountAdmissionStore.AdmissionDecision;
import tech.starryapi.account.allocation.AccountAllocationCategory;
import tech.starryapi.apikey.ApiKeyPrincipal;
import tech.starryapi.apikey.ApiKeyService;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.model.BillingQuote;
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
import tech.starryapi.platform.openai.OpenAiResponseFactory;
import tech.starryapi.platform.openai.OpenAiResponseOwnerStore;
import tech.starryapi.platform.openai.OpenAiResponseStateStore;
import tech.starryapi.platform.openai.OpenAiUpstreamClient;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.proxy.tier.DefaultSourceTierPlanner;
import tech.starryapi.proxy.tier.TierRuntime;
import tech.starryapi.proxy.tier.TierSessionBindings;
import tech.starryapi.sourcetier.SourceTierRegistry;
import tech.starryapi.sourcetier.SourceTierSnapshot;
import tech.starryapi.sourcetier.SourceTierSnapshot.Tier;
import tech.starryapi.sourcetier.SourceTierSnapshot.VendorConfig;
import tech.starryapi.stats.StatsService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The models of a plugin and the source tiers, the Responses chains, and the Codex heuristics, through a facade that has a REAL
 * tier planner, a real account pool and a real routing: the facade of the other plugin tests runs with the tiers switched
 * off, so a model that the tier planner takes for another vendor's, and plans over that vendor's accounts, was invisible
 * there. Whatever the spelling, the tiers configured, or the endpoint, an account that is not a plugin's never gets a plugin
 * model's prompt, and a plugin's account never gets another model's.
 */
@Timeout(120)
class ProxyFacadePluginTierIsolationTest {

    private static final PlatformUsage USAGE = new PlatformUsage(8_000, 1_000, BigDecimal.ZERO, 0, 0, 0);
    private static final PlatformCompletionResult ANSWER = new PlatformCompletionResult("OK", USAGE);
    private static final BillingQuote QUOTE = new BillingQuote(
        new BigDecimal("0.000003"), new BigDecimal("0.000015"), new BigDecimal("0.0000003"),
        new BigDecimal("0.00000375"), new BigDecimal("0.000003"));
    private static final List<String> ENTRIES = List.of("chat", "messages", "responses", "gemini");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final DefaultModelCatalogProvider modelCatalog = new DefaultModelCatalogProvider();
    private final ModelPoolKeyResolver keyResolver = new ModelPoolKeyResolver(modelCatalog);
    private final ApiKeyService apiKeyService = mock(ApiKeyService.class);
    private final AccountAdmissionStore admissionStore = mock(AccountAdmissionStore.class);
    private final SourceTierRegistry registry = mock(SourceTierRegistry.class);
    private final PaymentSettingsService payments = mock(PaymentSettingsService.class);
    private final ModelPricingService pricing = mock(ModelPricingService.class);
    private final AccountSettingsService accountSettings = mock(AccountSettingsService.class);
    private final ModelMappingService modelMapping = mock(ModelMappingService.class);
    private final RateLimiterService rateLimiter = mock(RateLimiterService.class);
    private final AnthropicUpstreamClient anthropicClient = mock(AnthropicUpstreamClient.class);
    private final KiroUpstreamClient kiroClient = mock(KiroUpstreamClient.class);
    private final OpenAiUpstreamClient openAiClient = mock(OpenAiUpstreamClient.class);
    private final OpenAiResponseOwnerStore ownerStore = mock(OpenAiResponseOwnerStore.class);
    private final OpenAiResponseStateStore stateStore = new OpenAiResponseStateStore(objectMapper);
    private final StatsService statsService = mock(StatsService.class);
    private final ApiKeyPrincipal principal = new ApiKeyPrincipal("key-1", "test", null, BigDecimal.ZERO);
    private final ProxyProperties properties = new ProxyProperties();
    private final AtomicLong clock = new AtomicLong();
    private final TierSessionBindings bindings = new TierSessionBindings(properties, clock::get);
    private final PluginUpstreamHub hub = new PluginUpstreamHub();

    private final List<ProxyAccountEntity> accounts = new ArrayList<>();
    /** What the clients were asked, in order: {@code account<-model}, and {@code RESP:account<-model} for the Responses upstream of a relay. */
    private final List<String> dispatched = new ArrayList<>();
    private final Set<String> failing = new HashSet<>();
    private ProxyFacade facade;
    private AccountPoolService accountPool;

    // ---- fixtures ----

    private static ModelCatalogCustomization customModel(String id, String provider, String family) {
        return new ModelCatalogCustomization(id, id, null, provider, family, id, "OPENAI_CHAT_COMPLETIONS",
            "/v1/chat/completions", 128000, provider + " model", true, null);
    }

    private static ProxyAccountEntity pluginAccount(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("WorkBuddy");
        account.setAuthMethod("api-key");
        account.setBaseUrl("plugin://workbuddy/" + accountId + "/v1");
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    private static ProxyAccountEntity relayAccount(String accountId, String provider) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod("api-key");
        account.setBaseUrl("https://relay.example/v1");
        account.setAccessToken("sk-relay");
        account.setEnabled(true);
        return account;
    }

    private static ProxyAccountEntity kiroAccount(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("BuilderId");
        account.setAuthMethod("idc");
        account.setAccessToken("kiro-token");
        account.setRegion("us-east-1");
        account.setEnabled(true);
        return account;
    }

    private static ProxyAccountEntity anthropicKey(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("Anthropic");
        account.setAuthMethod("api-key");
        account.setAccessToken("sk-ant");
        account.setEnabled(true);
        return account;
    }

    private static ProxyAccountEntity officialOpenAi(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("OpenAI");
        account.setAuthMethod("api-key");
        account.setAccessToken("sk-openai");
        account.setEnabled(true);
        return account;
    }

    private static Tier tier(String vendor, String tierId, int level, String factor, AccountAllocationCategory category) {
        return new Tier(vendor, tierId, level, tierId, new BigDecimal(factor), EnumSet.of(category), true, true, null);
    }

    /** An official tier and a compatible one for {@code vendor}: what an administrator configures for a vendor with relays. */
    private static SourceTierSnapshot tiersFor(String vendor) {
        return SourceTierSnapshot.of(5L,
            List.of(new VendorConfig(vendor, true, false, false, true, 16, true, 5L)),
            List.of(
                tier(vendor, "official", 1, "1", AccountAllocationCategory.OFFICIAL_API_KEY),
                tier(vendor, "compat", 2, "0.5", AccountAllocationCategory.COMPATIBLE_API_KEY)),
            List.of(), List.of(), List.of());
    }

    private static PaymentConfig paymentConfig() {
        return new PaymentConfig(false, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, 30, 3,
            List.of("alipay", "wxpay"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, "", "", "", "", "", "", "",
            "popup", false, new BigDecimal("0.10"), 10, null, null);
    }

    @BeforeEach
    void edges() {
        modelCatalog.applyCustomizations(List.of(
            customModel("workbuddy-glm-5.2", "WorkBuddy", "GLM"),
            customModel("workbuddy-gpt-5.3-codex", "WorkBuddy", "GPT"),
            customModel("or-kimi", "OpenRouter", "Kimi")));
        when(payments.config()).thenReturn(Mono.just(paymentConfig()));
        when(pricing.billingQuote(anyString(), anyBoolean(), any())).thenReturn(Mono.just(QUOTE));
        when(apiKeyService.authenticate(any())).thenReturn(Mono.just(principal));
        when(apiKeyService.reserveUsage(any(), anyString(), any(), anyString())).thenReturn(Mono.empty());
        when(apiKeyService.markUsageDispatched(any(), anyString())).thenReturn(Mono.empty());
        when(apiKeyService.markUsageDispatchedTiered(any(), anyString(), anyString())).thenReturn(
            Mono.just(new ApiKeyService.DispatchLease(Duration.ofSeconds(960), Duration.ofMinutes(59))));
        when(apiKeyService.accountUsage(any(), anyString(), any(), anyLong(), anyLong())).thenReturn(Mono.empty());
        when(apiKeyService.accountUsageServed(any(), anyString(), any(), anyLong(), anyLong(), anyString(), anyInt(), any()))
            .thenReturn(Mono.empty());
        when(apiKeyService.releaseUsage(any(), anyString(), anyBoolean(), anyString())).thenReturn(Mono.empty());
        when(rateLimiter.check("key-1")).thenReturn(new RateLimiterService.RateLimitResult(true, 0, 0, 0));
        when(modelMapping.apply(anyString(), anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountSettings.routingPolicy()).thenReturn(Mono.just(AccountDtos.RoutingPolicySettings.defaults()));
        when(statsService.log(any())).thenReturn(Mono.empty());
        when(ownerStore.remember(anyString(), anyString())).thenReturn(Mono.empty());
        when(ownerStore.findOwner(anyString())).thenReturn(Mono.empty());
        when(admissionStore.acquire(any())).thenAnswer(invocation ->
            Mono.just(new AdmissionDecision(true, UUID.randomUUID(), null, null, Instant.now().plusSeconds(600))));
        when(admissionStore.markDispatched(any())).thenReturn(Mono.empty());
        when(admissionStore.reconcile(any())).thenReturn(Mono.empty());
        when(admissionStore.releaseUnsent(any())).thenReturn(Mono.empty());
        when(admissionStore.abandon(any(), anyString())).thenReturn(Mono.empty());
        when(openAiClient.complete(any(), any(), anyString())).thenAnswer(invocation -> {
            ProxyAccountEntity account = invocation.getArgument(0);
            dispatched.add(account.getAccountId() + "<-" + invocation.getArgument(2));
            if (failing.contains(account.getAccountId())) {
                return Mono.error(new tech.starryapi.platform.upstream.UpstreamException(402, "credits exhausted", true));
            }
            return Mono.just(ANSWER);
        });
        when(openAiClient.completeResponses(any(), any(), anyString())).thenAnswer(invocation -> {
            ProxyAccountEntity account = invocation.getArgument(0);
            dispatched.add("RESP:" + account.getAccountId() + "<-" + invocation.getArgument(2));
            return Mono.just(ANSWER);
        });
        when(anthropicClient.complete(any(), any(), anyString())).thenAnswer(invocation -> {
            ProxyAccountEntity account = invocation.getArgument(0);
            dispatched.add("ANTH:" + account.getAccountId());
            return Mono.just(ANSWER);
        });
        when(kiroClient.complete(any(), any(), anyString())).thenAnswer(invocation -> {
            ProxyAccountEntity account = invocation.getArgument(0);
            dispatched.add("KIRO:" + account.getAccountId());
            return Mono.just(ANSWER);
        });
    }

    /** A facade with the real planner over {@code snapshot}, the real pool over {@code loaded}, and the real routing. */
    private void serve(SourceTierSnapshot snapshot, ProxyAccountEntity... loaded) {
        serve(snapshot, true, loaded);
    }

    /** As {@link #serve(SourceTierSnapshot, ProxyAccountEntity...)} with the host just started: the account cache is not loaded yet. */
    private void serveWithoutLoading(ProxyAccountEntity... loaded) {
        serve(SourceTierSnapshot.EMPTY, false, loaded);
    }

    private void serve(SourceTierSnapshot snapshot, boolean loadTheAccounts, ProxyAccountEntity... loaded) {
        accounts.clear();
        accounts.addAll(List.of(loaded));
        AccountSettingsService policySettings = mock(AccountSettingsService.class, invocation ->
            invocation.getMethod().getName().equals("defaultPoolPolicySettings")
                ? new AccountDtos.PoolPolicySettings(false, 5, 2, 50.0, 50.0, 70.0, 5, 1, true)
                : Answers.RETURNS_DEFAULTS.answer(invocation));
        AccountPoolPolicyService policy = new AccountPoolPolicyService(policySettings, mock(DatabaseClient.class), keyResolver);
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenAnswer(invocation -> Flux.fromIterable(
            accounts.stream().filter(account -> Boolean.TRUE.equals(account.getEnabled())).toList()));
        when(repository.findSwitchedOffByKind()).thenAnswer(invocation -> Flux.fromIterable(
            accounts.stream().filter(account -> !Boolean.TRUE.equals(account.getEnabled())).toList()));
        accountPool = spy(new AccountPoolService(repository, null, properties, policy));
        ReflectionTestUtils.setField(accountPool, "pluginUpstreams", hub);
        if (loadTheAccounts) {
            accountPool.refreshCache().block();
        }
        doReturn(Mono.empty()).when(accountPool).recordSuccess(anyString(), anyLong(), any());
        doReturn(Mono.empty()).when(accountPool).recordRequestFailure(anyString(), any(AccountPoolService.UpstreamErrorType.class),
            any(), anyString(), any(AccountPoolRequestContext.class));
        when(registry.snapshot()).thenReturn(snapshot);
        facade = new ProxyFacade(
            apiKeyService, accountPool, mock(AccountAutoSuspendService.class), accountSettings,
            mock(DisabledAccountScheduledTestService.class), modelCatalog, modelMapping, rateLimiter,
            new KiroPayloadFactory(objectMapper, modelCatalog), kiroClient, openAiClient,
            new OpenAiRequestAdapter(objectMapper, modelCatalog), new OpenAiResponseFactory(objectMapper), stateStore,
            new AnthropicRequestAdapter(objectMapper, modelCatalog), new AnthropicResponseFactory(objectMapper), anthropicClient,
            new GeminiRequestAdapter(objectMapper), new GeminiResponseFactory(objectMapper), payments, pricing, statsService,
            admissionStore, ownerStore,
            new TierRuntime(new DefaultSourceTierPlanner(registry, keyResolver, modelCatalog, accountPool, payments, pricing, bindings),
                bindings));
        PluginVendorRouting routing = new PluginVendorRouting(modelCatalog, hub);
        routing.useAccountPool(accountPool);
        ReflectionTestUtils.setField(facade, "pluginVendors", routing);
    }

    private PluginUpstream registerPlugin() {
        PluginUpstream upstream = new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }
        };
        hub.register("workbuddy", "WorkBuddy", upstream);
        return upstream;
    }

    /** Every kind of account a prompt for a plugin's model could be sent to by mistake, and the plugin's own. */
    private ProxyAccountEntity[] everyKindOfAccount() {
        return new ProxyAccountEntity[] {pluginAccount("wb-1"), relayAccount("relay-1", "OpenRouter"), kiroAccount("kiro-1"),
            anthropicKey("anthropic-1"), officialOpenAi("openai-1")};
    }

    private ResponseEntity<?> chat(String model) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model).put("max_tokens", 4096);
        body.putArray("messages").addObject().put("role", "user").put("content", "top secret prompt");
        return facade.chat(body, MockServerWebExchange.from(MockServerHttpRequest.post("/v1/chat/completions"))).block();
    }

    private ResponseEntity<?> messages(String model) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model).put("max_tokens", 4096);
        body.putArray("messages").addObject().put("role", "user").put("content", "top secret prompt");
        return facade.messages(body, MockServerWebExchange.from(MockServerHttpRequest.post("/v1/messages"))).block();
    }

    private ResponseEntity<?> responses(String model, String previousId) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model).put("input", "top secret prompt");
        if (previousId != null) {
            body.put("previous_response_id", previousId);
        }
        return facade.responses(body, MockServerWebExchange.from(MockServerHttpRequest.post("/v1/responses"))).block();
    }

    private ResponseEntity<?> gemini(String model) throws Exception {
        JsonNode body = objectMapper.readTree("{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"top secret prompt\"}]}]}");
        return facade.geminiGenerateContent(model, body,
            MockServerWebExchange.from(MockServerHttpRequest.post("/v1beta/models/" + model + ":generateContent"))).block();
    }

    /** Asks {@code entry} for {@code model}; what became of the request is the outcome, and what the clients were asked is {@link #dispatched}. */
    private String ask(String entry, String model) {
        dispatched.clear();
        return attempt(() -> switch (entry) {
            case "chat" -> chat(model);
            case "messages" -> messages(model);
            case "responses" -> responses(model, null);
            default -> gemini(model);
        });
    }

    private static String attempt(Callable<ResponseEntity<?>> call) {
        try {
            call.call();
            return "ok";
        } catch (Throwable failure) {
            return failure instanceof ApiException api ? "ApiException " + api.getStatus().value() + " " + api.getCode() : failure.toString();
        }
    }

    // ---- R1: a model of a plugin is never planned over the tiers of any vendor ----

    private static Stream<Arguments> tiersAndSpellingsOfAPluginModel() {
        List<String[]> cases = List.of(
            new String[] {"openai", "openai/workbuddy-glm-5.2"}, new String[] {"anthropic", "anthropic/workbuddy-glm-5.2"},
            new String[] {"google", "google/workbuddy-glm-5.2"}, new String[] {"google", "gemini/workbuddy-glm-5.2"},
            new String[] {"deepseek", "deepseek/workbuddy-glm-5.2"},
            // The plain spelling, with the tiers of the vendor the catalog lists the model under, and with those of the common vendors.
            new String[] {"workbuddy", "workbuddy-glm-5.2"}, new String[] {"workbuddy", "openai/workbuddy-glm-5.2"},
            new String[] {"openai", "workbuddy-glm-5.2"}, new String[] {"anthropic", "workbuddy-glm-5.2"});
        return cases.stream().flatMap(each -> ENTRIES.stream().map(entry -> Arguments.of(each[0], each[1], entry)));
    }

    @ParameterizedTest(name = "tiers of {0}, model {1}, {2}")
    @MethodSource("tiersAndSpellingsOfAPluginModel")
    void aPluginModelIsServedByThePluginsAccountsOnlyWhateverTiersAreConfigured(String tiersOf, String model, String entry) {
        registerPlugin();
        serve(tiersFor(tiersOf), everyKindOfAccount());

        String outcome = ask(entry, model);

        assertThat(outcome).isEqualTo("ok");
        assertThat(dispatched).as("who was sent the prompt").containsExactly("wb-1<-" + model);
    }

    @ParameterizedTest(name = "tiers of {0}, model {1}, {2}")
    @MethodSource("tiersAndSpellingsOfAPluginModel")
    void whenThePluginIsNotRunningTheModelIsServedByNobodyWhateverTiersAreConfigured(String tiersOf, String model, String entry) {
        // Nothing registered in this process: only the plugin's account says whose the model is.
        serve(tiersFor(tiersOf), everyKindOfAccount());

        String outcome = ask(entry, model);

        assertThat(outcome).isEqualTo("ApiException 503 NO_AVAILABLE_ACCOUNT");
        assertThat(dispatched).as("nothing was sent to anybody").isEmpty();
    }

    @ParameterizedTest(name = "tiers of {0}, {1}")
    @MethodSource("tiersAndEntries")
    void aTierSelectorAfterAPluginModelStaysPartOfItsNameWhateverTiersAreConfigured(String tiersOf, String entry) {
        registerPlugin();
        // With tiers of the vendor the model is listed under, "@official" would be that vendor's tier selector and be taken off the name.
        serve(tiersFor(tiersOf), everyKindOfAccount());

        String outcome = ask(entry, "workbuddy-glm-5.2@official");

        assertThat(outcome).isEqualTo("ok");
        assertThat(dispatched).as("the plugin is asked for the model as it was named").containsExactly("wb-1<-workbuddy-glm-5.2@official");
    }

    static Stream<Arguments> tiersAndEntries() {
        return Stream.of("workbuddy", "openai").flatMap(tiersOf -> ENTRIES.stream().map(entry -> Arguments.of(tiersOf, entry)));
    }

    static Stream<String> entries() {
        return ENTRIES.stream();
    }

    @ParameterizedTest
    @MethodSource("entries")
    void theModelsOfOtherVendorsAreServedAsTheyWereBeforePluginsWhetherOrNotAPluginRuns(String entry) {
        // The planner and the pools as they were: no plugin, no account that points at one.
        serve(tiersFor("openai"), relayAccount("relay-1", "OpenRouter"), kiroAccount("kiro-1"), anthropicKey("anthropic-1"),
            officialOpenAi("openai-1"));
        List<String> before = new ArrayList<>();
        for (String model : List.of("gpt-5.4", "or-kimi", "claude-sonnet-4.5", "openai/gpt-5.4", "gpt-5.4@official")) {
            before.add(model + " " + ask(entry, model) + " " + dispatched);
        }

        registerPlugin();
        serve(tiersFor("openai"), everyKindOfAccount());
        List<String> withPlugin = new ArrayList<>();
        for (String model : List.of("gpt-5.4", "or-kimi", "claude-sonnet-4.5", "openai/gpt-5.4", "gpt-5.4@official")) {
            withPlugin.add(model + " " + ask(entry, model) + " " + dispatched);
        }

        assertThat(withPlugin).isEqualTo(before);
        assertThat(before).as("a request that was answered was sent to somebody").noneMatch(line -> line.contains(" ok ") && line.endsWith("[]"));
        assertThat(before).noneMatch(line -> line.contains("wb-1"));
    }

    // ---- R3: the -fast suffix and a trailing tier selector do not make a plugin model look foreign ----

    static Stream<Arguments> suffixedSpellingsOnEveryEntry() {
        return Stream.of("workbuddy-glm-5.2-fast", "workbuddy-glm-5.2@l2", "workbuddy-glm-5.2-fast@l2", "WorkBuddy-GLM-5.2@x")
            .flatMap(model -> ENTRIES.stream().map(entry -> Arguments.of(model, entry)));
    }

    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("suffixedSpellingsOnEveryEntry")
    void aSuffixedSpellingOfAPluginModelIsServedByThePluginsAccountsOnly(String model, String entry) {
        registerPlugin();
        serve(tiersFor("openai"), everyKindOfAccount());

        assertThat(ask(entry, model)).isEqualTo("ok");
        assertThat(dispatched).containsExactly("wb-1<-" + model);
    }

    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("suffixedSpellingsOnEveryEntry")
    void aSuffixedSpellingOfAPluginModelWhosePluginIsNotRunningIsServedByNobody(String model, String entry) {
        serve(tiersFor("openai"), everyKindOfAccount());

        assertThat(ask(entry, model)).isEqualTo("ApiException 503 NO_AVAILABLE_ACCOUNT");
        assertThat(dispatched).isEmpty();
    }

    // ---- R2: an account a plugin serves is never the owner of a Responses chain ----

    @Test
    void thePluginsAnswerIsKeptLikeARelaysAndItsAccountIsNoOwnerOfTheChain() {
        registerPlugin();
        serve(SourceTierSnapshot.EMPTY, everyKindOfAccount());

        ResponseEntity<?> first = responses("workbuddy-glm-5.2", null);

        assertThat(dispatched).containsExactly("wb-1<-workbuddy-glm-5.2");
        String id = ((JsonNode) first.getBody()).path("id").asString("");
        assertThat(id).isNotBlank();
        verify(ownerStore, never()).remember(anyString(), anyString());
        assertThat(stateStore.ownerAccountId(id)).as("kept without an owner, as a relay's answer is").isNull();
        assertThat(stateStore.canExpand(id)).as("and the chain can be taken up from the host's own copy").isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"gpt-5.4", "or-kimi", "openai-compatible/foo"})
    void aChainThatNamesAPluginsAccountAsItsOwnerIsNotContinuedOnItByAnotherModel(String model) {
        registerPlugin();
        serve(SourceTierSnapshot.EMPTY, everyKindOfAccount());
        // Whatever put it there (a record from before, a fault): the owner of the chain is said to be the plugin's account.
        when(ownerStore.findOwner("resp_chain")).thenReturn(Mono.just("wb-1"));

        String outcome = attempt(() -> responses(model, "resp_chain"));

        assertThat(dispatched).as("%s: %s", model, outcome).noneMatch(entry -> entry.contains("wb-1"));
    }

    @Test
    void aChainThatBeganOnAnotherAccountIsNotContinuedOnThePluginsAccountEither() {
        registerPlugin();
        serve(SourceTierSnapshot.EMPTY, everyKindOfAccount());
        when(ownerStore.findOwner("resp_chain")).thenReturn(Mono.just("openai-1"));

        String outcome = attempt(() -> responses("workbuddy-glm-5.2", "resp_chain"));

        assertThat(outcome).isEqualTo("ok");
        assertThat(dispatched).as("the plugin's model is the plugin's, whoever owned the chain").containsExactly("wb-1<-workbuddy-glm-5.2");
    }

    @Test
    void aChainOfAPluginModelContinuesOnThePluginWithItsOwnHistory() {
        registerPlugin();
        serve(SourceTierSnapshot.EMPTY, everyKindOfAccount());
        String id = ((JsonNode) responses("workbuddy-glm-5.2", null).getBody()).path("id").asString("");
        dispatched.clear();

        assertThat(attempt(() -> responses("workbuddy-glm-5.2", id))).isEqualTo("ok");

        assertThat(dispatched).containsExactly("wb-1<-workbuddy-glm-5.2");
    }

    // ---- R4: a plugin model whose id has "codex" in it is not Codex-only ----

    @ParameterizedTest
    @ValueSource(strings = {"chat", "responses"})
    void aPluginModelWhoseIdMentionsCodexFailsOverLikeEveryOtherModel(String entry) {
        registerPlugin();
        serve(SourceTierSnapshot.EMPTY, pluginAccount("wb-1"), pluginAccount("wb-2"), pluginAccount("wb-3"));
        failing.add("wb-1");
        failing.add("wb-2");

        String outcome = ask(entry, "workbuddy-gpt-5.3-codex");

        assertThat(outcome).as("it went on to the account that answers").isEqualTo("ok");
        assertThat(dispatched).as("the accounts that failed were not the end of the request, as they are for a Codex-only model")
            .hasSizeGreaterThanOrEqualTo(2).startsWith("wb-1<-workbuddy-gpt-5.3-codex").endsWith("wb-3<-workbuddy-gpt-5.3-codex")
            .allMatch(sent -> sent.startsWith("wb-") && sent.endsWith("<-workbuddy-gpt-5.3-codex"));
    }

    // ---- what a request does while the host does not know yet ----

    @ParameterizedTest
    @MethodSource("entries")
    void aRequestRoutedBeforeTheAccountCacheWasLoadedIsRefusedOnceItsAccountsAreKnownAndNeverSentToAnotherAccount(String entry) {
        // The cache is loaded by the selection of the account, after the route was chosen: nothing said the model was a plugin's
        // then, and the pool of another route is asked. By the time the request would be sent the cache has the plugin's account.
        serveWithoutLoading(everyKindOfAccount());

        String outcome = ask(entry, "workbuddy-glm-5.2");

        // Isolation may refuse before dispatch (no account of this custom vendor) or at send time (plugin model met
        // another account). Either way the prompt must not leave the gateway.
        assertThat(outcome).isIn("ApiException 503 UPSTREAM_ERROR", "ApiException 503 NO_AVAILABLE_ACCOUNT");
        assertThat(dispatched).as("the prompt was sent to nobody").isEmpty();
    }

    @ParameterizedTest
    @MethodSource("entries")
    void withNoAccountThatPointsAtAPluginARequestForAPluginModelGoesWhereAnyModelOfNoKnownVendorDoes(String entry) {
        // Nothing in the host says the model is a plugin's: no plugin has run here and none of its accounts exists.
        serve(SourceTierSnapshot.EMPTY, relayAccount("relay-1", "OpenRouter"),
            relayAccount("generic-1", "OpenAI-compatible"), kiroAccount("kiro-1"), anthropicKey("anthropic-1"),
            officialOpenAi("openai-1"));

        ask(entry, "workbuddy-glm-5.2");

        assertThat(dispatched).hasSize(1)
            .allMatch(sent -> sent.contains("generic-1"))
            .noneMatch(sent -> sent.contains("wb-") || sent.contains("relay-1"));
    }
}
