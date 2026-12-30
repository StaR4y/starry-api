package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.AbstractList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.plugin.PluginUpstreamHub;

/**
 * Which models belong to a plugin: while it serves them, after it stopped (the models stay in the catalog and nobody else may
 * serve them), and after a restart in which it did not start (only its accounts are left to tell). And that a deployment
 * that has never had a plugin is asked nothing. And the spellings the facade's own catalog lookup would still take for a plugin
 * model (other case, {@code -} and {@code _} left out or swapped, a path in front): they are the plugin's too, and a look-alike
 * of a model of any other provider never is.
 */
class PluginVendorRoutingTest {

    private static final String MODEL = "workbuddy-glm-5.2";

    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final PluginVendorRouting routing = new PluginVendorRouting(catalog, hub);

    private static ModelCatalogCustomization model(String id, String provider) {
        return new ModelCatalogCustomization(id, id, null, provider, "Other", id, "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions",
            128000, "model", true, null);
    }

    private PluginUpstream upstream() {
        return request -> Flux.empty();
    }

    private static ProxyAccountEntity account(String accountId, String provider, String baseUrl) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setId((long) accountId.hashCode());
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod("api-key");
        account.setBaseUrl(baseUrl);
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    /** A pool that holds {@code accounts}, as the host holds the accounts it loaded. */
    private AccountPoolService poolOf(ProxyAccountEntity... accounts) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(accounts));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        routing.useAccountPool(pool);
        return pool;
    }

    private void catalogWithPluginModels() {
        catalog.applyCustomizations(List.of(
            model(MODEL, "WorkBuddy"),
            model("workbuddy-claude-4", "WorkBuddy"),
            model("or-kimi", "OpenRouter")));
    }

    private static ModelDtos.ModelSpec spec(String id, String provider) {
        return new ModelDtos.ModelSpec(id, id, provider, "Other", "model", id, List.of("TEXT"), 128000, 8192, id);
    }

    /** A catalog that lists exactly these models, in this order: the order decides which of two look-alikes is found first. */
    private static ModelCatalogProvider catalogOf(ModelDtos.ModelSpec... specs) {
        return catalogOf(List.of(specs));
    }

    private static ModelCatalogProvider catalogOf(List<ModelDtos.ModelSpec> models) {
        return new ModelCatalogProvider() {
            @Override
            public List<ModelDtos.ModelSpec> models() {
                return models;
            }

            @Override
            public Optional<String> targetFor(String modelId) {
                return Optional.empty();
            }
        };
    }

    // ---- nothing to claim ----

    @Test
    void whereNoPluginHasEverRegisteredAndNoAccountPointsAtOneNothingIsClaimedAndNothingIsLookedUp() {
        ModelCatalogProvider untouched = mock(ModelCatalogProvider.class);
        PluginVendorRouting bare = new PluginVendorRouting(untouched, hub);
        AccountPoolService pool = mock(AccountPoolService.class);
        bare.useAccountPool(pool);

        assertThat(bare.vendorOf(MODEL)).isEmpty();
        assertThat(bare.vendorOf("or-kimi")).isEmpty();
        assertThat(bare.vendorOf(null)).isEmpty();
        // The spellings the catalog's lenient lookup takes are not looked up either: without a plugin there is nothing to claim.
        assertThat(bare.vendorOf("workbuddy-glm5.2")).isEmpty();
        assertThat(bare.vendorOf("WorkBuddy_GLM_5.2")).isEmpty();

        // Two volatile reads and no more: the catalog is not even opened.
        verifyNoInteractions(untouched);
        verify(pool, org.mockito.Mockito.times(5)).pluginBoundProviders();
    }

    @Test
    void aRoutingWithoutAPoolAndWithoutRegistrationsClaimsNothingEither() {
        catalogWithPluginModels();

        assertThat(routing.vendorOf(MODEL)).isEmpty();
        assertThat(routing.vendorOf("workbuddy_glm5.2")).isEmpty();
    }

    @Test
    void accountsThatPointAtNoPluginClaimNothing() {
        catalogWithPluginModels();
        poolOf(account("net-1", "WorkBuddy", "https://relay.example/v1"), account("or-1", "OpenRouter", "https://openrouter.ai/api/v1"));

        assertThat(routing.vendorOf(MODEL)).as("same provider name, reached over the network: not a plugin's").isEmpty();
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("nor is a spelling of it").isEmpty();
        assertThat(routing.vendorOf("or-kimi")).isEmpty();
    }

    // ---- while the plugin runs ----

    @Test
    void aPluginThatServesAVendorOwnsItsModelsUnderTheNameItRegistered() {
        catalogWithPluginModels();
        hub.register("workbuddy", " WorkBuddy ", upstream());

        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.vendorOf("  starry/WorkBuddy-GLM-5.2 ")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-claude-4")).contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).as("another custom vendor's model").isEmpty();
        assertThat(routing.vendorOf("not-in-the-catalog")).isEmpty();
        assertThat(routing.vendorOf("")).isEmpty();
        assertThat(routing.vendorOf(null)).isEmpty();
    }

    // ---- after the plugin stopped ----

    @Test
    void aVendorWhosePluginStoppedKeepsItsModelsAndNobodyElseServesThem() {
        catalogWithPluginModels();
        PluginUpstream running = upstream();
        hub.register("workbuddy", "WorkBuddy", running);
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");

        hub.unregister(running);

        assertThat(hub.isVendor("WorkBuddy")).isFalse();
        assertThat(routing.vendorOf(MODEL)).as("the catalog's name for the provider").contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-claude-4")).contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).isEmpty();
    }

    @Test
    void aVendorWhosePluginWasRevokedKeepsItsModelsToo() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());

        hub.revoke("workbuddy");

        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).isEmpty();
    }

    @Test
    void whoStoppedServesNoAccountAndTheRetestFilterTakesNone() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.revoke("workbuddy");
        var filter = routing.accountFilter(routing.vendorOf(MODEL).orElseThrow(), MODEL);

        assertThat(filter.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).as("the plugin can not be asked").isFalse();
        assertThat(filter.test(account("net-1", "WorkBuddy", "https://relay.example/v1"))).isFalse();
        assertThat(filter.test(account("or-1", "OpenRouter", "https://openrouter.ai/api/v1"))).isFalse();
        assertThat(filter.test(account("relay-1", "OpenAI-compatible", "https://relay.example/v1"))).isFalse();
        assertThat(filter.test(null)).isFalse();
    }

    // ---- after a restart in which the plugin did not start ----

    @Test
    void anAccountThatPointsAtAPluginMakesItsProvidersModelsThePluginsWithoutAnyRegistration() {
        catalogWithPluginModels();
        poolOf(account("wb-1", " workbuddy ", "plugin://workbuddy/wb-1/v1"));

        assertThat(hub.hasEverRegistered()).as("the plugin did not start").isFalse();
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-claude-4")).contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).as("another vendor").isEmpty();
    }

    @Test
    void thePluginTakesOverTheNameItIsGivenWhenItDoesStart() {
        catalogWithPluginModels();
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");

        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.accountFilter("WorkBuddy", MODEL).test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1")))
            .as("and now it can be asked").isTrue();
    }

    // ---- what is never claimed ----

    @Test
    void aBuiltInProviderIsNeverClaimedWhateverAnAccountOrAStoppedPluginSays() {
        catalogWithPluginModels();
        List<String> builtIns = catalog.models().stream()
            .filter(spec -> AccountPlatforms.isFirstClassAccountProvider(spec.provider()))
            .map(spec -> spec.id())
            .limit(40)
            .toList();
        assertThat(builtIns).isNotEmpty();
        // An account that points at a plugin but says it is an OpenAI, Anthropic, Google, DeepSeek or Kiro account.
        poolOf(
            account("p-1", "OpenAI", "plugin://x/p-1/v1"),
            account("p-2", "Anthropic", "plugin://x/p-2/v1"),
            account("p-3", "Google", "plugin://x/p-3/v1"),
            account("p-4", "DeepSeek", "plugin://x/p-4/v1"),
            account("p-5", "BuilderId", "plugin://x/p-5/v1"));

        for (String builtIn : builtIns) {
            assertThat(routing.vendorOf(builtIn)).as(builtIn).isEmpty();
        }
    }

    @Test
    void aCatalogThatChangesIsReadAgain() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        assertThat(routing.vendorOf(MODEL)).isEmpty();
        assertThat(routing.vendorOf("workbuddy-glm5.2")).isEmpty();

        catalogWithPluginModels();

        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("the lenient index is rebuilt with the exact one").contains("WorkBuddy");
    }

    // ---- spellings the facade's own catalog lookup would still take for a plugin model ----

    /** The spellings below are what the catalog's lenient lookup reads as {@link #MODEL}: another case, {@code -} and {@code _} left out or swapped, a path. */
    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddy-GLM-5.2", "WORKBUDDY_GLM5.2", "workbuddyglm5.2",
        "workbuddy-_glm-_5.2", "someone/workbuddy-glm-5.2", "a/b/workbuddy_glm5.2", "  starry/Workbuddy_GLM_5.2 ",
        "starry/someone/workbuddy-glm5.2", "someone/workbuddyglm5.2"})
    void aLenientSpellingOfAPluginModelIsThePluginsWhileItRuns(String spelling) {
        catalogWithPluginModels();
        hub.register("workbuddy", " WorkBuddy ", upstream());

        assertThat(routing.vendorOf(spelling)).contains("WorkBuddy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddy-GLM-5.2", "someone/workbuddy-glm-5.2", "workbuddyglm5.2"})
    void aLenientSpellingOfAPluginModelIsStillTheirsAfterThePluginStoppedAndAfterItWasRevoked(String spelling) {
        catalogWithPluginModels();
        PluginUpstream running = upstream();
        hub.register("workbuddy", "WorkBuddy", running);
        hub.unregister(running);
        assertThat(routing.vendorOf(spelling)).as("stopped").contains("WorkBuddy");

        hub.revoke("workbuddy");

        assertThat(routing.vendorOf(spelling)).as("revoked").contains("WorkBuddy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddy-GLM-5.2", "someone/workbuddy-glm-5.2", "workbuddyglm5.2"})
    void aLenientSpellingOfAPluginModelIsTheirsAfterARestartInWhichThePluginDidNotStartToo(String spelling) {
        catalogWithPluginModels();
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));

        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(routing.vendorOf(spelling)).contains("WorkBuddy");
    }

    @Test
    void aLenientSpellingOfAnotherModelOfThePluginIsThePluginsToo() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf("workbuddy_claude_4")).contains("WorkBuddy");
        assertThat(routing.vendorOf("WorkBuddyClaude4")).contains("WorkBuddy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm-5.3", "workbuddy-glm", "glm-5.2", "glm5.2", "workbuddy-glm-5.2-preview", "xworkbuddy-glm-5.2",
        "workbuddy-glm-5.2/", "workbuddy.glm.5.2", "workbuddy glm 5.2", "workbuddy-glm-5.2:thinking",
        "-", "_", "---", "/", "a/", "starry/", "workbuddy-glm-5.2 "})
    void aModelThatOnlyResemblesAPluginModelIsNotClaimed(String resembling) {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));

        assertThat(routing.vendorOf(resembling)).as(resembling).isEmpty();
    }

    @Test
    void anIdOfNothingButSeparatorsIsNobodysAndMakesNothingTheirs() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        PluginVendorRouting routing = new PluginVendorRouting(catalogOf(spec("---", "WorkBuddy"), spec("workbuddy/", "WorkBuddy")), hub);

        assertThat(routing.vendorOf("---")).as("its exact id").contains("WorkBuddy");
        for (String nothing : List.of("-", "_", "-_-", "a/", "a/-", "x/y/_")) {
            assertThat(routing.vendorOf(nothing)).as(nothing).isEmpty();
        }
    }

    // ---- a look-alike of a model of any other provider is never claimed ----

    @Test
    void noSpellingOfABuiltInModelIsClaimedWhateverThePluginsListUnderLookAlikeIds() {
        // The plugin's models have the compact ids of built-in ones (the first with {@code claude-sonnet-4.5}), under a path.
        catalog.applyCustomizations(List.of(
            model("workbuddy/claude-sonnet-4.5", "WorkBuddy"),
            model("workbuddy-claude-sonnet-4.5", "WorkBuddy"),
            model("workbuddy/gpt-5.4", "WorkBuddy"),
            model("workbuddy/gemini_2.5_pro", "WorkBuddy"),
            model("workbuddy/deepseek-chat", "WorkBuddy"),
            model(MODEL, "WorkBuddy")));
        hub.register("workbuddy", "WorkBuddy", upstream());
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));
        List<String> builtIns = catalog.models().stream()
            .filter(spec -> AccountPlatforms.isFirstClassAccountProvider(spec.provider()))
            .map(ModelDtos.ModelSpec::id)
            .toList();
        assertThat(builtIns).hasSizeGreaterThan(50).contains("claude-sonnet-4.5");

        for (String builtIn : builtIns) {
            for (String spelling : List.of(builtIn, builtIn.toUpperCase(Locale.ROOT), builtIn.replace('-', '_'), builtIn.replace("-", ""),
                builtIn.replace("-", "").replace("_", ""), "starry/" + builtIn, "someone/" + builtIn)) {
                assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
            }
        }
        // While the plugin's own models, the exact ones and their look-alikes, are claimed.
        assertThat(routing.vendorOf("workbuddy-claude-sonnet-4.5")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy_claude_sonnet_4.5")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy/claude-sonnet-4.5")).as("its exact id, though a built-in has its local part").contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy/gpt-5.4")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy/deepseek-chat")).contains("WorkBuddy");
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
    }

    @Test
    void aBuiltInModelStaysOnItsOwnRouteWhileAPluginModelWithTheSameLocalPartIsTheirsByItsExactId() {
        catalog.applyCustomizations(List.of(model("workbuddy/claude-sonnet-4.5", "WorkBuddy"), model("workbuddy-claude-sonnet-4.5", "WorkBuddy")));
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf("claude-sonnet-4.5")).as("the bare built-in id stays on its own route").isEmpty();
        assertThat(routing.vendorOf("claude_sonnet_4.5")).isEmpty();
        assertThat(routing.vendorOf("claudesonnet4.5")).isEmpty();
        assertThat(routing.vendorOf("Claude-Sonnet-4.5")).isEmpty();
        assertThat(routing.vendorOf("starry/claude-sonnet-4.5")).isEmpty();
        assertThat(routing.vendorOf("workbuddy-claude-sonnet-4.5")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy/claude-sonnet-4.5")).contains("WorkBuddy");
    }

    @Test
    void aLenientSpellingOfAnotherCustomVendorsModelIsNotClaimed() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());

        for (String spelling : List.of("or-kimi", "or_kimi", "OR-KIMI", "orkimi", "x/or-kimi", "starry/or_kimi")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
        }
    }

    @Test
    void aVendorThatIsNoPluginsIsNotClaimedEvenWhenItsModelIsListedUnderAPluginsLookAlikeId() {
        // Only WorkBuddy has a plugin; OpenRouter's model has the compact id of WorkBuddy's.
        hub.register("workbuddy", "WorkBuddy", upstream());
        PluginVendorRouting routing = new PluginVendorRouting(
            catalogOf(spec("workbuddy-glm-5.2", "WorkBuddy"), spec("openrouter/workbuddy_glm_5.2", "OpenRouter")), hub);

        assertThat(routing.vendorOf("openrouter/workbuddy_glm_5.2")).as("its own exact id").isEmpty();
        assertThat(routing.vendorOf("workbuddy-glm-5.2")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("the first listing of the compact id is the plugin's").contains("WorkBuddy");
    }

    // ---- exact beats compact; of two with the same compact id the first listed decides ----

    @Test
    void anIdTheCatalogListsDecidesEvenWhenAModelListedBeforeItHasTheSameCompactId() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        // The other vendor's model is first, and has the compact id of the plugin's.
        PluginVendorRouting routing = new PluginVendorRouting(
            catalogOf(spec("a/workbuddy_glm_5.2", "OpenRouter"), spec("workbuddy-glm-5.2", "WorkBuddy")), hub);

        assertThat(routing.vendorOf("workbuddy-glm-5.2")).as("exact: the plugin's model, though the compact id would find another").contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("compact: the first listing, the other vendor's").isEmpty();
        assertThat(routing.vendorOf("a/workbuddy_glm_5.2")).isEmpty();
    }

    @Test
    void anIdTheCatalogListsAsAnotherVendorsIsNotTheirsEvenWhenAPluginModelListedBeforeItHasTheSameCompactId() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        PluginVendorRouting routing = new PluginVendorRouting(
            catalogOf(spec("workbuddy-glm-5.2", "WorkBuddy"), spec("workbuddy_glm_5.2", "OpenRouter")), hub);

        assertThat(routing.vendorOf("workbuddy_glm_5.2")).as("exact: the other vendor's model, not the plugin's look-alike").isEmpty();
        assertThat(routing.vendorOf("WorkBuddy_GLM_5.2")).as("the same, in another case").isEmpty();
        assertThat(routing.vendorOf("workbuddy-glm-5.2")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("compact: the first listing, the plugin's").contains("WorkBuddy");
    }

    @Test
    void ofTwoPluginVendorsModelsWithTheSameCompactIdTheFirstListedDecidesAsInTheFacade() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("acme", "AcmeAI", upstream());
        PluginVendorRouting workBuddyFirst = new PluginVendorRouting(
            catalogOf(spec("workbuddy-glm-5.2", "WorkBuddy"), spec("acme/workbuddy_glm_5.2", "AcmeAI")), hub);
        PluginVendorRouting acmeFirst = new PluginVendorRouting(
            catalogOf(spec("acme/workbuddy_glm_5.2", "AcmeAI"), spec("workbuddy-glm-5.2", "WorkBuddy")), hub);

        assertThat(workBuddyFirst.vendorOf("workbuddy-glm5.2")).contains("WorkBuddy");
        assertThat(acmeFirst.vendorOf("workbuddy-glm5.2")).contains("AcmeAI");
        assertThat(workBuddyFirst.vendorOf("workbuddy-glm-5.2")).as("exact").contains("WorkBuddy");
        assertThat(acmeFirst.vendorOf("workbuddy-glm-5.2")).as("exact, whatever the order").contains("WorkBuddy");
        assertThat(acmeFirst.vendorOf("acme/workbuddy_glm_5.2")).as("exact").contains("AcmeAI");
    }

    @Test
    void aVendorKnownOnlyByItsAccountsHasTheLenientSpellingDecidedByTheFirstListingToo() {
        // Not registered: only the account of the pool says that WorkBuddy is a plugin's.
        PluginVendorRouting routing = new PluginVendorRouting(
            catalogOf(spec("workbuddy-glm-5.2", "WorkBuddy"), spec("workbuddy_glm_5.2", "OpenRouter")), hub);
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1")));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        routing.useAccountPool(pool);

        assertThat(routing.vendorOf("workbuddy-glm5.2")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy_glm_5.2")).as("exact: OpenRouter's").isEmpty();
    }

    // ---- the suffixes the rest of the host reads through: a tier selector and -fast ----

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm-5.2@economy", "workbuddy-glm-5.2@l2", "WorkBuddy-GLM-5.2@x", "workbuddy-glm-5.2-fast",
        "workbuddy-glm-5.2-fast@l2", "WORKBUDDY-GLM-5.2-FAST", "workbuddy_glm_5.2-fast", "workbuddy-glm5.2@x", "starry/workbuddy-glm-5.2-fast",
        "someone/workbuddy-glm-5.2@x", "workbuddy-glm-5.2@"})
    void aTrailingTierSelectorAndTheFastSuffixDoNotMakeAPluginModelLookForeign(String spelling) {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());
        assertThat(routing.vendorOf(spelling)).as("while the plugin runs").contains("WorkBuddy");

        hub.revoke("workbuddy");

        assertThat(routing.vendorOf(spelling)).as("and after it stopped").contains("WorkBuddy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm-5.2@economy", "workbuddy-glm-5.2-fast", "workbuddy-glm-5.2-fast@l2", "workbuddy_glm5.2@x"})
    void aSuffixedSpellingIsAPluginModelAfterARestartInWhichThePluginDidNotStartToo(String spelling) {
        catalogWithPluginModels();
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));

        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(routing.vendorOf(spelling)).contains("WorkBuddy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy-glm-5.3@x", "workbuddy-glm-5.2@a@b", "@x", "-fast", "@", "workbuddy-glm-5.2-fast-fast",
        "workbuddy-glm-5.2-slow", "glm-5.2@x", "x@workbuddy-glm-5.2", "fast"})
    void aSuffixedNameThatIsNoPluginModelIsNotClaimed(String model) {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf(model)).as(model).isEmpty();
    }

    @Test
    void aSuffixedSpellingOfAnotherVendorsModelIsNotClaimed() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());

        for (String spelling : List.of("or-kimi@x", "or-kimi-fast", "or_kimi-fast@l2", "starry/or-kimi@x")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
        }
    }

    @Test
    void noSuffixedSpellingOfABuiltInModelIsEverClaimed() {
        catalog.applyCustomizations(List.of(model("workbuddy/claude-sonnet-4.5", "WorkBuddy"), model(MODEL, "WorkBuddy")));
        hub.register("workbuddy", "WorkBuddy", upstream());
        poolOf(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));
        List<String> builtIns = catalog.models().stream()
            .filter(spec -> AccountPlatforms.isFirstClassAccountProvider(spec.provider()))
            .map(ModelDtos.ModelSpec::id)
            .toList();
        assertThat(builtIns).hasSizeGreaterThan(50);

        for (String builtIn : builtIns) {
            for (String spelling : List.of(builtIn + "-fast", builtIn + "@l2", builtIn + "-fast@l2", builtIn.toUpperCase(Locale.ROOT) + "@x",
                "starry/" + builtIn + "@x", builtIn.replace('-', '_') + "-fast")) {
                assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
            }
        }
    }

    @Test
    void anIdTheCatalogListsWithAnAtSignOrFastInItIsFoundByItsExactIdBeforeAnySuffixIsTakenOff() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("acme", "AcmeAI", upstream());
        // The plugin lists a model whose id ends in -fast, and another vendor's model has the id it would be taken for without it.
        PluginVendorRouting routing = new PluginVendorRouting(
            catalogOf(spec("shared-model", "OpenRouter"), spec("shared-model-fast", "WorkBuddy"), spec("tagged@v2", "AcmeAI")), hub);

        assertThat(routing.vendorOf("shared-model-fast")).as("its exact id: the plugin's").contains("WorkBuddy");
        assertThat(routing.vendorOf("shared-model")).as("the other vendor's").isEmpty();
        assertThat(routing.vendorOf("tagged@v2")).as("an id with an @ in it, listed").contains("AcmeAI");
        assertThat(routing.vendorOf("tagged@v2@l2")).as("without the selector it is the listed id").contains("AcmeAI");
        assertThat(routing.vendorOf("shared-model-fast@l2")).as("without the selector it is the listed id").contains("WorkBuddy");
    }

    // ---- accounts that are switched off still say whose vendor a provider is ----

    /** A pool that holds {@code enabled} and has read {@code switchedOff}, as the host has after it loaded its accounts. */
    private AccountPoolService poolReading(List<ProxyAccountEntity> enabled, List<ProxyAccountEntity> switchedOff) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.fromIterable(enabled));
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.fromIterable(switchedOff));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        routing.useAccountPool(pool);
        return pool;
    }

    @Test
    void aVendorWhoseOnlyPluginAccountIsDisabledOrSuspendedIsStillThePluginsWithoutAnyRegistration() {
        catalogWithPluginModels();
        ProxyAccountEntity off = account("wb-off", "WorkBuddy", "plugin://workbuddy/wb-off/v1");
        off.setEnabled(false);
        poolReading(List.of(), List.of(off));

        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy_glm5.2")).contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm-5.2-fast")).contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).as("another vendor").isEmpty();
        assertThat(routing.accountFilter("WorkBuddy", MODEL).test(off)).as("and nothing serves it").isFalse();
    }

    @Test
    void disablingTheLastPluginAccountOfAStoppedPluginDoesNotOpenTheGenericPoolToItsModels() {
        catalogWithPluginModels();
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        ProxyAccountEntity enabled = account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1");
        ProxyAccountEntity disabled = account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1");
        disabled.setEnabled(false);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(enabled), Flux.empty());
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.empty(), Flux.just(disabled));
        when(repository.findByAccountId("wb-1")).thenReturn(Mono.just(disabled));
        when(repository.save(org.mockito.ArgumentMatchers.any(ProxyAccountEntity.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        routing.useAccountPool(pool);
        assertThat(routing.vendorOf(MODEL)).as("enabled").contains("WorkBuddy");

        pool.suspend("wb-1", "AUTH", "revoked").block();
        assertThat(routing.vendorOf(MODEL)).as("suspended here: claimed at once").contains("WorkBuddy");

        pool.refreshCache().block();
        assertThat(routing.vendorOf(MODEL)).as("and after the cache was loaded again, from the table").contains("WorkBuddy");
    }

    // ---- an account that names a plugin says nothing for a provider that plugin does not serve ----

    @Test
    void anAccountOfAnotherProviderThatPointsAtAPluginThatHasRunHereMakesNothingThePlugins() {
        catalogWithPluginModels();
        // An OpenRouter account whose Base URL names the WorkBuddy plugin: an edit, a mistake.
        poolOf(account("or-1", "OpenRouter", "plugin://workbuddy/or-1/v1"));
        assertThat(routing.vendorOf("or-kimi")).as("the plugin has not run here: it can not be checked, the account's word stands (fails closed)")
            .contains("OpenRouter");

        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf("or-kimi")).as("it runs, and serves WorkBuddy and nothing else").isEmpty();
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
        hub.revoke("workbuddy");
        assertThat(routing.vendorOf("or-kimi")).as("and when it stopped again: it did run here, and never served OpenRouter").isEmpty();
        assertThat(routing.vendorOf(MODEL)).as("its own vendor stays claimed").contains("WorkBuddy");
    }

    @Test
    void oneAccountThatNamesAPluginThatNeverRanIsEnoughForTheClaimWhateverTheOthersSay() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());
        poolOf(account("or-1", "OpenRouter", "plugin://workbuddy/or-1/v1"), account("or-2", "OpenRouter", "plugin://some-other-plugin/or-2/v1"));

        assertThat(routing.vendorOf("or-kimi")).as("the second names a plugin that has not run here").contains("OpenRouter");
    }

    @Test
    void aPoolThatDoesNotSayWhichPluginsItsAccountsNameLeavesTheClaimAsTheProvidersOwn() {
        catalogWithPluginModels();
        hub.register("workbuddy", "WorkBuddy", upstream());
        AccountPoolService pool = mock(AccountPoolService.class);
        when(pool.pluginBoundProviders()).thenReturn(java.util.Set.of("openrouter"));
        routing.useAccountPool(pool);

        assertThat(routing.vendorOf("or-kimi")).contains("OpenRouter");
    }

    @Test
    void aProviderIsAPluginProviderByAnySignAndABuiltInOneNever() {
        assertThat(routing.isPluginProvider("WorkBuddy")).as("nothing is known").isFalse();
        hub.register("workbuddy", "WorkBuddy", upstream());
        assertThat(routing.isPluginProvider("WorkBuddy")).isTrue();
        assertThat(routing.isPluginProvider(" workbuddy ")).as("any case, any blanks").isTrue();
        assertThat(routing.isPluginProvider("OpenRouter")).isFalse();
        assertThat(routing.isPluginProvider("OpenAI")).as("a built-in provider never").isFalse();
        assertThat(routing.isPluginProvider(null)).isFalse();
        assertThat(routing.isPluginProvider(" ")).isFalse();
        hub.revoke("workbuddy");
        assertThat(routing.isPluginProvider("WorkBuddy")).as("stopped: still the plugin's").isTrue();
        poolOf(account("odd-1", "OpenAI", "plugin://workbuddy/odd-1/v1"));
        assertThat(routing.isPluginProvider("OpenAI")).as("whatever an account says").isFalse();
    }

    // ---- one snapshot: built once, not per request ----

    @Test
    void theExactAndTheLenientIndexAreBuiltTogetherOncePerCatalogSnapshotAndNotPerRequest() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        AtomicInteger reads = new AtomicInteger();
        List<ModelDtos.ModelSpec> models = new AbstractList<>() {
            private final List<ModelDtos.ModelSpec> specs = List.of(spec(MODEL, "WorkBuddy"), spec("or-kimi", "OpenRouter"));

            @Override
            public ModelDtos.ModelSpec get(int index) {
                return specs.get(index);
            }

            @Override
            public int size() {
                return specs.size();
            }

            @Override
            public java.util.Iterator<ModelDtos.ModelSpec> iterator() {
                reads.incrementAndGet();
                return specs.iterator();
            }
        };
        PluginVendorRouting routing = new PluginVendorRouting(catalogOf(models), hub);

        for (int request = 0; request < 5; request++) {
            assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
            assertThat(routing.vendorOf("workbuddy_glm5.2")).contains("WorkBuddy");
            assertThat(routing.vendorOf("or_kimi")).isEmpty();
            assertThat(routing.vendorOf("nothing-like-it")).isEmpty();
        }

        assertThat(reads.get()).as("the catalog's models are walked once, whatever is asked").isEqualTo(1);
    }
}
