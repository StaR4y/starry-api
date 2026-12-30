package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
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
 * Whose a model is when the enabled models of the catalog do not say: one an administrator switched off, one that was deleted
 * from the catalog, one that was never synced to it, a mistyped one. A plugin's model must not take the route of a model nobody
 * knows (a built-in account, a third party's relay), whatever became of its catalog entry; the plugin answers it, or the request
 * fails because the plugin is not there. And that this reaches no model that another provider lists.
 */
class PluginVendorRoutingUnlistedModelsTest {

    private static final String MODEL = "workbuddy-glm-5.2";
    private static final String PREFIX = "workbuddy-";

    /** What the plugin is doing when the request comes. */
    enum State {
        RUNNING, STOPPED, REVOKED, ACCOUNT_ONLY
    }

    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final PluginVendorRouting routing = new PluginVendorRouting(catalog, hub);

    private static ModelCatalogCustomization model(String id, String provider) {
        return new ModelCatalogCustomization(id, id, null, provider, "Other", id, "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions",
            128000, "model", true, null);
    }

    private static ModelCatalogCustomization switchedOff(String id, String provider) {
        return new ModelCatalogCustomization(id, id, null, provider, "Other", id, "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions",
            128000, "model", false, null);
    }

    private static ModelDtos.ModelSpec spec(String id, String provider) {
        return new ModelDtos.ModelSpec(id, id, provider, "Other", "model", id, List.of("TEXT"), 128000, 8192, id);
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

    private static PluginUpstream upstream() {
        return request -> Flux.empty();
    }

    /** A catalog that lists exactly these models, one snapshot after the other as it is told to list others. */
    private static final class ChangingCatalog implements ModelCatalogProvider {
        private volatile List<ModelDtos.ModelSpec> models = List.of();
        private volatile List<ModelDtos.ManagedModelResponse> managed = List.of();

        /** The only model that is switched off, which {@link #managedModels()} lists besides the enabled ones. */
        void listSwitchedOff(String id, String provider) {
            managed = List.of(new ModelDtos.ManagedModelResponse(id, id, null, provider, "Other", id, "OPENAI_CHAT_COMPLETIONS",
                "/v1/chat/completions", 128000, "model", false, false, null, null));
        }

        @Override
        public List<ModelDtos.ManagedModelResponse> managedModels() {
            return managed;
        }

        void list(ModelDtos.ModelSpec... specs) {
            models = List.of(specs);
        }

        void list(List<ModelDtos.ModelSpec> specs) {
            models = List.copyOf(specs);
        }

        @Override
        public List<ModelDtos.ModelSpec> models() {
            return models;
        }

        @Override
        public Optional<String> targetFor(String modelId) {
            return Optional.empty();
        }
    }

    private AccountPoolService poolOf(PluginVendorRouting forRouting, ProxyAccountEntity... accounts) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(accounts));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        forRouting.useAccountPool(pool);
        return pool;
    }

    /** Puts the plugin in {@code state}, for the routing under test, with {@code prefix} declared when it registers (null for none). */
    private void inState(State state, String prefix) {
        inState(state, prefix, routing);
    }

    private void inState(State state, String prefix, PluginVendorRouting forRouting) {
        switch (state) {
            case RUNNING -> hub.register("workbuddy", "WorkBuddy", prefix, upstream());
            case STOPPED -> {
                PluginUpstream running = upstream();
                hub.register("workbuddy", "WorkBuddy", prefix, running);
                hub.unregister(running);
            }
            case REVOKED -> {
                hub.register("workbuddy", "WorkBuddy", prefix, upstream());
                hub.revoke("workbuddy");
            }
            case ACCOUNT_ONLY -> poolOf(forRouting, account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));
            default -> throw new IllegalStateException();
        }
    }

    /** The spellings of {@code id} that the host reads as that model: its case, a path, the gateway's prefix, a tier selector, -fast. */
    private static List<String> spellingsOf(String id) {
        return List.of(id, id.toUpperCase(Locale.ROOT), "starry/" + id, "someone/" + id, id + "@l2", id + "-fast", id + "-fast@l2",
            "  " + id + " ");
    }

    // ================================================================= a model an administrator switched off

    @ParameterizedTest
    @EnumSource(State.class)
    void aModelSwitchedOffIsStillThePluginsAndItsSpellingsToo(State state) {
        catalog.applyCustomizations(List.of(model("workbuddy-claude-4", "WorkBuddy"), switchedOff(MODEL, "WorkBuddy")));
        assertThat(catalog.models()).extracting(ModelDtos.ModelSpec::id).as("not offered").doesNotContain(MODEL);
        assertThat(catalog.managedModels()).extracting(ModelDtos.ManagedModelResponse::id).as("but managed").contains(MODEL);
        inState(state, null);

        for (String spelling : spellingsOf(MODEL)) {
            assertThat(routing.vendorOf(spelling)).as(spelling).contains("WorkBuddy");
        }
        for (String spelling : List.of("workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddyGLM5.2", "x/workbuddy_glm5.2@l2")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).contains("WorkBuddy");
        }
        assertThat(routing.vendorOf("workbuddy-glm-5.3")).as("a model that is not one of them").isEmpty();
    }

    @Test
    void aModelSwitchedOffThatBecomesEnabledAgainIsStillThePluginsAndOneSwitchedOffLaterToo() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");

        catalog.applyCustomizations(List.of(switchedOff(MODEL, "WorkBuddy")));
        assertThat(routing.vendorOf(MODEL)).as("switched off").contains("WorkBuddy");

        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        assertThat(routing.vendorOf(MODEL)).as("switched on again").contains("WorkBuddy");
    }

    @Test
    void aBuiltInModelSwitchedOffAndAnotherCustomVendorsAreNotClaimed() {
        hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());
        catalog.applyCustomizations(List.of(
            switchedOff("claude-sonnet-4.5", "Anthropic"),
            switchedOff("or-kimi", "OpenRouter"),
            switchedOff(MODEL, "WorkBuddy")));
        assertThat(catalog.managedModels()).extracting(ModelDtos.ManagedModelResponse::id).contains("claude-sonnet-4.5", "or-kimi");

        for (String spelling : spellingsOf("claude-sonnet-4.5")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
        }
        for (String spelling : spellingsOf("or-kimi")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
        }
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");
    }

    @Test
    void ofTwoModelsWithTheSameCompactIdTheEnabledOneDecidesAsInTheFacadeAndTheSwitchedOffOneIsFoundByItsExactIdOnly() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        // The facade reads the enabled models: OpenRouter's is what workbuddy-glm5.2 is taken for. The plugin's switched-off one is its own id.
        catalog.applyCustomizations(List.of(switchedOff("workbuddy-glm-5.2", "WorkBuddy"), model("workbuddy_glm_5.2", "OpenRouter")));

        assertThat(routing.vendorOf("workbuddy-glm-5.2")).as("its exact id").contains("WorkBuddy");
        assertThat(routing.vendorOf("workbuddy-glm5.2")).as("the compact id of an enabled model of another vendor").isEmpty();
        assertThat(routing.vendorOf("workbuddy_glm_5.2")).as("its exact id").isEmpty();
    }

    @Test
    void aCatalogWhoseSwitchedOffModelsChangeWhileItsEnabledOnesDoNotIsReadAgain() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog changing = new ChangingCatalog();
        changing.list(spec("or-kimi", "OpenRouter"));
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        assertThat(forChanging.vendorOf(MODEL)).isEmpty();

        changing.listSwitchedOff(MODEL, "WorkBuddy");

        assertThat(forChanging.vendorOf(MODEL)).as("the enabled models are the list they were, the managed ones a new one").contains("WorkBuddy");
    }

    @Test
    void aCatalogThatDoesNotSayWhichModelsAreSwitchedOffIsReadAsItAlwaysWas() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog plain = new ChangingCatalog();
        plain.list(spec(MODEL, "WorkBuddy"), spec("or-kimi", "OpenRouter"));
        PluginVendorRouting forPlain = new PluginVendorRouting(plain, hub);

        assertThat(forPlain.vendorOf(MODEL)).contains("WorkBuddy");
        assertThat(forPlain.vendorOf("workbuddy_glm5.2")).contains("WorkBuddy");
        assertThat(forPlain.vendorOf("or-kimi")).isEmpty();
    }

    // ================================================================= a model deleted from the catalog

    @ParameterizedTest
    @EnumSource(State.class)
    void aModelDeletedFromTheCatalogIsStillThePluginsAndItsSpellingsToo(State state) {
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy"), model("workbuddy-claude-4", "WorkBuddy")));
        inState(state, null);
        assertThat(routing.vendorOf(MODEL)).as("while it is listed").contains("WorkBuddy");

        catalog.applyCustomizations(List.of(model("workbuddy-claude-4", "WorkBuddy")));
        assertThat(catalog.managedModels()).extracting(ModelDtos.ManagedModelResponse::id).as("gone").doesNotContain(MODEL);

        for (String spelling : spellingsOf(MODEL)) {
            assertThat(routing.vendorOf(spelling)).as(spelling).contains("WorkBuddy");
        }
        for (String spelling : List.of("workbuddy-glm5.2", "workbuddy_glm_5.2", "WorkBuddyGLM5.2", "x/workbuddy_glm5.2@l2")) {
            assertThat(routing.vendorOf(spelling)).as(spelling).contains("WorkBuddy");
        }
        assertThat(routing.vendorOf("workbuddy-glm-5.3")).as("a model that was never listed, and no prefix was declared").isEmpty();
    }

    @Test
    void aDeletedModelIsKeptForTheLifeOfTheProcessWhateverBecomesOfTheCatalogAfterwards() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        assertThat(routing.vendorOf(MODEL)).contains("WorkBuddy");

        catalog.applyCustomizations(List.of());
        assertThat(routing.vendorOf(MODEL)).as("nothing is listed").contains("WorkBuddy");
        catalog.applyCustomizations(List.of(model("or-kimi", "OpenRouter")));
        assertThat(routing.vendorOf(MODEL)).as("something else is").contains("WorkBuddy");
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        catalog.applyCustomizations(List.of());
        assertThat(routing.vendorOf(MODEL)).as("listed and deleted again").contains("WorkBuddy");
    }

    @Test
    void aModelThatWasDeletedBeforeAnyRequestWasRoutedIsNobodysUnlessThePluginDeclaredItsPrefix() {
        // The routing reads the catalog when it is first asked, which is not before a plugin shows: a model that was gone by then was never seen.
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        catalog.applyCustomizations(List.of());
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(routing.vendorOf(MODEL)).isEmpty();

        PluginUpstreamHub declaring = new PluginUpstreamHub();
        declaring.register("workbuddy", "WorkBuddy", PREFIX, upstream());
        assertThat(new PluginVendorRouting(catalog, declaring).vendorOf(MODEL)).as("with the prefix declared").contains("WorkBuddy");
    }

    @Test
    void whatTheCatalogListsNowDecidesBeforeWhatItListedBefore() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog changing = new ChangingCatalog();
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        changing.list(spec("workbuddy-glm-5.2", "WorkBuddy"));
        assertThat(forChanging.vendorOf("workbuddy-glm-5.2")).contains("WorkBuddy");

        // Deleted, and another vendor lists a model that the facade's lookup takes workbuddy-glm-5.2 for.
        changing.list(spec("workbuddy_glm_5.2", "OpenRouter"));

        assertThat(forChanging.vendorOf("workbuddy-glm-5.2")).as("the compact id of a listed model of another vendor").isEmpty();
        assertThat(forChanging.vendorOf("workbuddy_glm_5.2")).isEmpty();

        // Both are deleted: the last listing of the id is what is remembered, and the plugin's is the older one.
        changing.list();
        assertThat(forChanging.vendorOf("workbuddy-glm-5.2")).as("last listed as the plugin's").contains("WorkBuddy");
        assertThat(forChanging.vendorOf("workbuddy_glm_5.2")).as("last listed as another vendor's").isEmpty();
    }

    @Test
    void aModelThatMovedToAnotherProviderIsThatProvidersWhenItIsDeletedAndNotThePlugins() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog changing = new ChangingCatalog();
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        changing.list(spec("shared-model", "WorkBuddy"));
        assertThat(forChanging.vendorOf("shared-model")).contains("WorkBuddy");
        changing.list(spec("shared-model", "OpenRouter"));
        assertThat(forChanging.vendorOf("shared-model")).isEmpty();

        changing.list();

        assertThat(forChanging.vendorOf("shared-model")).as("remembered as OpenRouter's, which no plugin serves").isEmpty();
    }

    @Test
    void aDeletedModelOfAnotherVendorOrOfABuiltInProviderIsNeverClaimed() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog changing = new ChangingCatalog();
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        changing.list(spec("or-kimi", "OpenRouter"), spec("claude-sonnet-4.5", "Anthropic"), spec("gpt-5.4", "OpenAI"), spec(MODEL, "WorkBuddy"));
        for (String id : List.of("or-kimi", "claude-sonnet-4.5", "gpt-5.4")) {
            assertThat(forChanging.vendorOf(id)).isEmpty();
        }
        assertThat(forChanging.vendorOf(MODEL)).contains("WorkBuddy");

        changing.list();

        for (String id : List.of("or-kimi", "claude-sonnet-4.5", "gpt-5.4")) {
            for (String spelling : spellingsOf(id)) {
                assertThat(forChanging.vendorOf(spelling)).as(spelling).isEmpty();
            }
        }
        assertThat(forChanging.vendorOf(MODEL)).contains("WorkBuddy");
    }

    @Test
    void aVendorThatBecomesAPluginsAfterItsModelsWereListedKeepsThemWhenTheyAreDeleted() {
        // The catalog was read while no plugin served WorkBuddy (an account made a plugin known, and the claim went through
        // the account): what a deployment of plugins lists is kept whether or not the vendor is a plugin's when it is listed.
        ChangingCatalog changing = new ChangingCatalog();
        changing.list(spec(MODEL, "WorkBuddy"));
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        hub.register("other", "Other", upstream());
        assertThat(forChanging.vendorOf(MODEL)).as("WorkBuddy is nobody's yet").isEmpty();

        hub.register("workbuddy", "WorkBuddy", upstream());
        changing.list();

        assertThat(forChanging.vendorOf(MODEL)).as("and the plugin that came later has the model that was deleted meanwhile").contains("WorkBuddy");
    }

    @Test
    void onlyAFixedNumberOfListedIdsIsRememberedAndTheOnesBeyondItAreNot() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        ChangingCatalog changing = new ChangingCatalog();
        PluginVendorRouting forChanging = new PluginVendorRouting(changing, hub);
        int listed = PluginVendorRouting.MAX_REMEMBERED_IDS + 500;
        List<ModelDtos.ModelSpec> specs = new ArrayList<>();
        for (int index = 0; index < listed; index++) {
            specs.add(spec("wbm" + index, "WorkBuddy"));
        }
        changing.list(specs);
        assertThat(forChanging.vendorOf("wbm0")).as("listed").contains("WorkBuddy");
        assertThat(forChanging.vendorOf("wbm" + (listed - 1))).as("listed").contains("WorkBuddy");

        changing.list();

        long kept = 0;
        for (int index = 0; index < listed; index++) {
            if (forChanging.vendorOf("wbm" + index).isPresent()) {
                kept++;
            }
        }
        assertThat(kept).as("the ids kept after they were deleted").isGreaterThanOrEqualTo(PluginVendorRouting.MAX_REMEMBERED_IDS)
            .isLessThan(listed);
    }

    // ================================================================= an id nobody lists: the plugin's declared prefix

    @ParameterizedTest
    @EnumSource(State.class)
    void anIdNobodyListsThatStartsWithThePrefixThePluginDeclaredIsThePluginsWhateverItIsDoing(State state) {
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy"), model("or-kimi", "OpenRouter")));
        // Before the plugin shows, the prefix is not known: only registering tells it (a restart in which the plugin did not start
        // knows the vendor by its account, and that is all it knows).
        if (state == State.ACCOUNT_ONLY) {
            poolOf(routing, account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"));
            assertThat(routing.vendorOf("workbuddy-brand-new-9")).as("the prefix is not known yet").isEmpty();
            hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());
            hub.revoke("workbuddy");
        } else {
            inState(state, PREFIX);
        }

        for (String unlisted : List.of("workbuddy-brand-new-9", "workbuddy-glm-5.22", "workbuddy-glm", "workbuddy-")) {
            for (String spelling : spellingsOf(unlisted)) {
                assertThat(routing.vendorOf(spelling)).as(spelling).contains("WorkBuddy");
            }
        }
        assertThat(routing.vendorOf("workbuddy-new/with/a/path")).as("whatever follows the prefix").contains("WorkBuddy");
        assertThat(routing.vendorOf(MODEL)).as("a listed model of the plugin").contains("WorkBuddy");
        assertThat(routing.vendorOf("or-kimi")).as("a model of another vendor").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"workbuddy", "workbuddy_brand_new", "workbuddybrand", "xworkbuddy-brand", "brand-new-workbuddy-9", "wb-9",
        "or-new-model", "", " ", "starry/", "/workbuddy", "-workbuddy-"})
    void anIdThatDoesNotStartWithThePrefixIsNobodys(String id) {
        hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());

        assertThat(routing.vendorOf(id)).as(id).isEmpty();
    }

    @Test
    void thePrefixIsComparedInLowerCaseWhateverCaseItWasDeclaredIn() {
        hub.register("workbuddy", "WorkBuddy", "  WorkBuddy-  ", upstream());

        assertThat(routing.vendorOf("workbuddy-new")).contains("WorkBuddy");
        assertThat(routing.vendorOf("WORKBUDDY-NEW")).contains("WorkBuddy");
        assertThat(routing.vendorOf("WorkBuddy-New")).contains("WorkBuddy");
    }

    @Test
    void aPluginThatDeclaresNoPrefixClaimsNoUnlistedId() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("blank", "Blank", "   ", upstream());
        hub.register("none", "None", null, upstream());

        for (String id : List.of("workbuddy-brand-new-9", "blank-brand-new-9", "none-brand-new-9", "brand-new-9")) {
            assertThat(routing.vendorOf(id)).as(id).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"RUNNING", "STOPPED", "REVOKED"})
    void aDeclaredPrefixNeverTakesAnIdAnotherProviderListsABuiltInOneAmongThem(State state) {
        // The plugin declares a prefix that the ids of built-in models start with too.
        inState(state, "claude-");
        List<String> builtIns = catalog.models().stream()
            .filter(spec -> AccountPlatforms.isFirstClassAccountProvider(spec.provider()))
            .map(ModelDtos.ModelSpec::id)
            .toList();
        assertThat(builtIns).hasSizeGreaterThan(50).contains("claude-sonnet-4.5");

        for (String builtIn : builtIns) {
            for (String spelling : List.of(builtIn, builtIn.toUpperCase(Locale.ROOT), builtIn.replace('-', '_'), builtIn.replace("-", ""),
                "starry/" + builtIn, "someone/" + builtIn, builtIn + "-fast", builtIn + "@l2", builtIn + "-fast@l2")) {
                assertThat(routing.vendorOf(spelling)).as(spelling).isEmpty();
            }
        }
        assertThat(routing.vendorOf("claude-never-listed-9")).as("an id that nobody lists is the declared prefix's").contains("WorkBuddy");
    }

    @Test
    void aDeclaredPrefixNeverTakesAnIdAnotherVendorListsWhetherItIsAPluginsOrARelaysSwitchedOffOrDeleted() {
        catalog.applyCustomizations(List.of(
            model(MODEL, "WorkBuddy"),
            model("workbuddy-acme-1", "AcmeAI"),
            switchedOff("workbuddy-acme-2", "AcmeAI"),
            model("workbuddy-relay-1", "OpenRouter"),
            switchedOff("workbuddy-relay-2", "OpenRouter"),
            model("workbuddy-relay-3", "OpenRouter")));
        hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());
        hub.register("acme", "AcmeAI", upstream());

        assertThat(routing.vendorOf("workbuddy-acme-1")).as("a plugin's listed model").contains("AcmeAI");
        assertThat(routing.vendorOf("workbuddy-acme-2")).as("a plugin's switched-off model").contains("AcmeAI");
        assertThat(routing.vendorOf("Workbuddy_Acme_1")).as("its compact id").contains("AcmeAI");
        assertThat(routing.vendorOf("workbuddy-relay-1")).as("a relay's listed model").isEmpty();
        assertThat(routing.vendorOf("workbuddy-relay-2")).as("a relay's switched-off model").isEmpty();
        assertThat(routing.vendorOf("workbuddy-relay-3@l2")).as("with a selector").isEmpty();
        assertThat(routing.vendorOf("workbuddy-relay-9")).as("one nobody lists").contains("WorkBuddy");

        // Deleted: the memory keeps them with their vendors.
        catalog.applyCustomizations(List.of(model(MODEL, "WorkBuddy")));
        assertThat(routing.vendorOf("workbuddy-acme-1")).as("deleted, a plugin's").contains("AcmeAI");
        assertThat(routing.vendorOf("workbuddy-relay-1")).as("deleted, a relay's").isEmpty();
        assertThat(routing.vendorOf("workbuddy-relay-2-fast")).as("deleted, a relay's, with the suffix").isEmpty();
    }

    @Test
    void ofTwoPluginsPrefixesTheLongerOneDecidesAndNeitherTakesTheOthersListedModel() {
        hub.register("wb", "WB", "wb-", upstream());
        hub.register("wbpro", "WBPro", "wb-pro-", upstream());
        catalog.applyCustomizations(List.of(model("wb-pro-1", "WB"), model("wb-2", "WBPro")));

        assertThat(routing.vendorOf("wb-pro-new")).as("the longer prefix").contains("WBPro");
        assertThat(routing.vendorOf("wb-new")).as("the shorter one").contains("WB");
        assertThat(routing.vendorOf("wb-pro-1")).as("listed under the other plugin's vendor: the catalog decides").contains("WB");
        assertThat(routing.vendorOf("wb-2")).as("listed under the other plugin's vendor: the catalog decides").contains("WBPro");
    }

    @Test
    void thePrefixOfASecondPluginIsTheSecondPluginsAndTheFirstKeepsItsOwn() {
        hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());
        hub.register("acme", "AcmeAI", "acme-", upstream());

        assertThat(routing.vendorOf("workbuddy-1")).contains("WorkBuddy");
        assertThat(routing.vendorOf("acme-1")).contains("AcmeAI");
        assertThat(routing.vendorOf("other-1")).isEmpty();
    }

    @Test
    void aPluginThatRegistersAgainWithAnotherPrefixKeepsTheOldOneAndHasTheNewOneToo() {
        hub.register("workbuddy", "WorkBuddy", PREFIX, upstream());
        hub.register("workbuddy", "WorkBuddy", "wb-", upstream());

        assertThat(routing.vendorOf("workbuddy-1")).as("the id of a model it had before").contains("WorkBuddy");
        assertThat(routing.vendorOf("wb-1")).contains("WorkBuddy");
    }

    @Test
    void aRegistrationThatIsRefusedLeavesNoPrefixBehind() {
        assertThatThrownBy(() -> hub.register("evil", "OpenAI", "gpt-", upstream())).isInstanceOf(IllegalArgumentException.class);
        hub.register("workbuddy", "WorkBuddy", upstream());
        assertThatThrownBy(() -> hub.register("evil", "WorkBuddy", "evil-", upstream())).isInstanceOf(IllegalStateException.class);

        assertThat(routing.vendorOf("gpt-9-unlisted")).isEmpty();
        assertThat(routing.vendorOf("evil-9-unlisted")).isEmpty();
        assertThat(hub.vendorByModelPrefix("gpt-9-unlisted")).isEmpty();
        assertThat(hub.vendorByModelPrefix("evil-9-unlisted")).isEmpty();
    }
}
