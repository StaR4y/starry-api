package tech.starryapi.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The pool of the accounts a plugin serves: which accounts are in it (the plugin's own, of the vendor, that the plugin says
 * serve the model, and not the ones already tried), that it is chosen from like every other pool, and that it is empty
 * whenever nothing serves the vendor.
 */
class AccountPoolServicePluginVendorTest {

    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    /** The accounts the plugin refuses to serve any model. */
    private final Set<String> refused = new java.util.concurrent.ConcurrentHashMap<String, Boolean>().keySet(Boolean.TRUE);

    private PluginUpstream plugin() {
        return new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                asked.add(accountId + "|" + model);
                return !refused.contains(accountId);
            }
        };
    }

    private static ProxyAccountEntity pluginAccount(long id, String accountId) {
        return account(id, accountId, "WorkBuddy", "plugin://workbuddy/" + accountId + "/v1");
    }

    private static ProxyAccountEntity account(long id, String accountId, String provider, String baseUrl) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setId(id);
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setBaseUrl(baseUrl);
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    private AccountPoolService pool(boolean affinity, ProxyAccountEntity... accounts) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(accounts));
        ProxyProperties properties = new ProxyProperties();
        properties.setAccountSelectionStrategy(ProxyProperties.AccountSelectionStrategy.STICKY);
        properties.setSessionAffinityEnabled(affinity);
        AccountPoolService service = new AccountPoolService(repository, null, properties);
        service.configurePluginUpstreams(hub);
        service.refreshCache().block();
        return service;
    }

    private static void assertNoAccount(reactor.core.publisher.Mono<ProxyAccountEntity> selection, String vendor) {
        assertThatThrownBy(selection::block).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.getCode()).isEqualTo("NO_AVAILABLE_ACCOUNT");
            assertThat(error.getStatus().value()).isEqualTo(503);
            assertThat(error.getMessage()).isEqualTo("No available " + vendor + " upstream account");
        });
    }

    @Test
    void anAccountThePluginServesIsChosenForTheVendorsModels() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));

        ProxyAccountEntity chosen = service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-glm-5.2", "key-1", null, null).block();

        assertThat(chosen.getAccountId()).isEqualTo("wb-1");
    }

    @Test
    void thePluginIsAskedForTheModelRoutingNamedTrimmedAndInLowerCase() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));

        service.selectPluginVendorAccountForPool("WorkBuddy", " WorkBuddy-GLM-5.2 ", "key-1", List.of(), null).block();

        assertThat(asked).contains("wb-1|workbuddy-glm-5.2").allMatch(question -> question.equals(question.toLowerCase()));
    }

    @Test
    void anAccountThePluginSaysDoesNotServeTheModelIsNotChosenWhileAnotherThatDoesIs() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        refused.add("wb-1");
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"), pluginAccount(2, "wb-2"));

        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block().getAccountId())
            .isEqualTo("wb-2");

        refused.add("wb-2");
        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null), "WorkBuddy");
    }

    @Test
    void theAccountsAlreadyTriedAreLeftOut() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"), pluginAccount(2, "wb-2"));

        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", List.of("wb-1"), null).block().getAccountId())
            .isEqualTo("wb-2");
        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", List.of("wb-1", "wb-2"), null), "WorkBuddy");
    }

    @Test
    void onlyThePluginsOwnAccountsOfTheVendorAreInThePoolWhateverElseTheyLookLike() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        // Same provider name, reached over the network; another vendor's plugin account; a generic custom vendor; an official key.
        ProxyAccountEntity sameNameOverTheNetwork = account(1, "net-1", "WorkBuddy", "https://relay.example/v1");
        ProxyAccountEntity otherVendor = account(2, "other-1", "Other", "plugin://workbuddy/other-1/v1");
        ProxyAccountEntity customVendor = account(3, "or-1", "OpenRouter", "https://openrouter.ai/api/v1");
        ProxyAccountEntity official = account(4, "oa-1", "OpenAI", null);
        AccountPoolService service = pool(false, sameNameOverTheNetwork, otherVendor, customVendor, official);

        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null), "WorkBuddy");
        assertThat(asked).as("the plugin is not asked about accounts that are not its own").isEmpty();
    }

    @Test
    void theVendorIsMatchedWithoutRegardToCaseOrBlanks() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        ProxyAccountEntity lower = account(1, "wb-1", " workbuddy ", "plugin://workbuddy/wb-1/v1");
        AccountPoolService service = pool(false, lower);

        assertThat(service.selectPluginVendorAccountForPool("WORKBUDDY", "workbuddy-x", "key-1", null, null).block().getAccountId())
            .isEqualTo("wb-1");
    }

    @Test
    void nothingIsInThePoolWhileNoPluginServesTheVendor() {
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));

        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null), "WorkBuddy");

        hub.register("workbuddy", "WorkBuddy", plugin());
        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block().getAccountId())
            .isEqualTo("wb-1");

        hub.revoke("workbuddy");
        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null), "WorkBuddy");
    }

    @Test
    void aPoolBuiltWithoutAPluginTableHasNoPluginAccounts() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(pluginAccount(1, "wb-1")));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();

        assertNoAccount(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null), "WorkBuddy");
    }

    @Test
    void aDisabledOrSuspendedAccountIsNotChosenEvenWhenThePluginServesIt() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        ProxyAccountEntity suspended = pluginAccount(1, "wb-1");
        suspended.setSuspendedAt(java.time.Instant.now());
        AccountPoolService service = pool(false, suspended, pluginAccount(2, "wb-2"));

        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block().getAccountId())
            .isEqualTo("wb-2");
    }

    @Test
    void aSessionKeepsItsAccountForAsLongAsThePluginServesTheModelWithIt() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        AccountPoolService service = pool(true, pluginAccount(1, "wb-1"), pluginAccount(2, "wb-2"));
        service.commitSessionAffinity("key-1:conversation", "wb-2");

        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1:conversation", null, null).block().getAccountId())
            .as("bound").isEqualTo("wb-2");

        refused.add("wb-2");
        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1:conversation", null, null).block().getAccountId())
            .as("the plugin no longer serves it with wb-2").isEqualTo("wb-1");
    }

    @Test
    void thePluginSelectionThatThrowsServesNothingAndTheOthersStayServed() {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                if (accountId.equals("wb-1")) {
                    throw new IllegalStateException("broken");
                }
                return true;
            }
        });
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"), pluginAccount(2, "wb-2"));

        assertThat(service.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block().getAccountId())
            .isEqualTo("wb-2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aPluginUrlPassesCreationOfACustomVendorAccountAndIsStoredAsItWasWritten() {
        R2dbcEntityTemplate template = mock(R2dbcEntityTemplate.class);
        DatabaseClient databaseClient = mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        RowsFetchSpec<AccountPoolService.AccountWriteResult> fetch = mock(RowsFetchSpec.class);
        Map<String, Object> bound = new HashMap<>();
        ProxyAccountEntity stored = pluginAccount(1, "wb-uid-1");
        when(template.getDatabaseClient()).thenReturn(databaseClient);
        when(databaseClient.sql(anyString())).thenReturn(spec);
        when(spec.bind(anyString(), any())).thenAnswer(invocation -> {
            bound.put(invocation.getArgument(0), invocation.getArgument(1));
            return spec;
        });
        when(spec.bindNull(anyString(), any())).thenAnswer(invocation -> {
            bound.put(invocation.getArgument(0), null);
            return spec;
        });
        when(spec.map(org.mockito.ArgumentMatchers.<BiFunction<Row, RowMetadata, AccountPoolService.AccountWriteResult>>any()))
            .thenReturn(fetch);
        when(fetch.one()).thenReturn(Mono.just(new AccountPoolService.AccountWriteResult(stored, true)));
        AccountPoolService service = new AccountPoolService(mock(ProxyAccountRepository.class), template, new ProxyProperties());

        ProxyAccountEntity created = service.create(new AccountDtos.CreateAccountRequest(
            "wb-uid-1", "My WorkBuddy", "0123456789abcdef0123456789abcdef", null, null, null, "cn", "api-key", "WorkBuddy",
            "plugin://workbuddy/wb-uid-1/v1", "uid-1", null, null, null, null, null, null, null, null, null, null, "#2F6FED", null, null)).block();

        assertThat(created).isSameAs(stored);
        assertThat(bound).containsEntry("accountId", "wb-uid-1")
            .containsEntry("provider", "WorkBuddy")
            .containsEntry("authMethod", "api-key")
            .containsEntry("baseUrl", "plugin://workbuddy/wb-uid-1/v1")
            .containsEntry("region", "cn")
            .containsEntry("upstreamAccountId", "uid-1")
            .containsEntry("badgeColor", "#2F6FED")
            .containsEntry("accessToken", "0123456789abcdef0123456789abcdef");
    }

    // ---- which providers the accounts of the pool say are a plugin's ----

    @Test
    void thePoolKnowsWhichProvidersItsPluginBoundAccountsHaveAndNoOthers() {
        ProxyAccountEntity disabled = account(4, "wb-off", "Disabled", "plugin://workbuddy/wb-off/v1");
        disabled.setEnabled(false);
        AccountPoolService service = pool(false,
            pluginAccount(1, "wb-1"),
            account(2, "other-1", " Other Vendor ", "PLUGIN://other/other-1/v1"),
            account(3, "net-1", "Ordinary", "https://relay.example/v1"),
            disabled);

        assertThat(service.pluginBoundProviders()).containsExactlyInAnyOrder("workbuddy", "other vendor");
    }

    @Test
    void aPoolWithoutPluginBoundAccountsHasNoSuchProvider() {
        AccountPoolService service = pool(false, account(3, "net-1", "WorkBuddy", "https://relay.example/v1"));

        assertThat(service.pluginBoundProviders()).isEmpty();
        assertThat(new AccountPoolService(mock(ProxyAccountRepository.class), null, new ProxyProperties()).pluginBoundProviders()).isEmpty();
    }

    @Test
    void aProviderIsLetGoWhenTheNextLoadOfTheCacheHasNoAccountOfItThatPointsAtAPlugin() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(
            Flux.just(pluginAccount(1, "wb-1")),
            Flux.just(account(1, "wb-1", "WorkBuddy", "https://relay.example/v1")),
            Flux.just(pluginAccount(1, "wb-1")),
            Flux.empty());
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).as("the account was edited away from its plugin").isEmpty();

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).as("the account is gone").isEmpty();
    }

    @Test
    void anAccountEditedToPointAtAPluginIsNoticedAtOnceAndOneEditedAwayIsLetGoAtTheNextLoad() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        ProxyAccountEntity cached = account(1, "wb-1", "WorkBuddy", "https://relay.example/v1");
        ProxyAccountEntity edited = pluginAccount(1, "wb-1");
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(cached), Flux.just(account(1, "wb-1", "WorkBuddy", "https://relay.example/v1")));
        when(repository.findByAccountId("wb-1")).thenReturn(Mono.just(edited));
        when(repository.save(any(ProxyAccountEntity.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).isEmpty();

        // resetState writes the account and puts the written one in the cache, as every edit of an account does.
        service.resetState("wb-1").block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        edited.setBaseUrl("https://relay.example/v1");
        service.resetState("wb-1").block();
        assertThat(service.pluginBoundProviders()).as("kept until the cache is loaded again: a vendor claimed too long fails closed")
            .containsExactly("workbuddy");
        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).isEmpty();
    }

    @Test
    void aNewPluginBoundAccountAndItsDeletionAreSeenAtOnce() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        ProxyAccountEntity created = pluginAccount(7, "wb-7");
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.empty());
        when(repository.findByAccountId("wb-7")).thenReturn(Mono.just(created));
        when(repository.save(any(ProxyAccountEntity.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(repository.deleteByAccountId("wb-7")).thenReturn(Mono.empty());
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();

        service.resetState("wb-7").block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.delete("wb-7").block();
        assertThat(service.pluginBoundProviders()).isEmpty();
    }

    @Test
    void forgettingTheCacheForgetsTheProvidersToo() {
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.invalidateAllCaches();

        assertThat(service.pluginBoundProviders()).isEmpty();
    }

    @Test
    void thePoolKnowsWhichPluginsTheAccountsOfAProviderPointAt() {
        AccountPoolService service = pool(false,
            pluginAccount(1, "wb-1"),
            account(2, "wb-2", "WorkBuddy", " PLUGIN://Other-Plugin/wb-2/v1"),
            account(3, "or-1", "OpenRouter", "plugin://workbuddy/or-1/v1"),
            account(4, "net-1", "Ordinary", "https://relay.example/v1"));

        assertThat(service.pluginOwnersOf("workbuddy")).containsExactlyInAnyOrder("workbuddy", "other-plugin");
        assertThat(service.pluginOwnersOf("openrouter")).containsExactly("workbuddy");
        assertThat(service.pluginOwnersOf("ordinary")).as("no account of it points at a plugin").isEmpty();
        assertThat(service.pluginOwnersOf("nobody")).isEmpty();
        assertThat(service.pluginOwnersOf(null)).isEmpty();
        assertThat(service.pluginOwnersOf("workbuddy")).isSameAs(service.pluginOwnersOf("workbuddy"));
    }

    // ---- the accounts that are switched off still say whose vendor a provider is ----

    private static ProxyAccountEntity switchedOff(ProxyAccountEntity account) {
        account.setEnabled(false);
        return account;
    }

    private AccountPoolService poolReading(List<ProxyAccountEntity> enabled, List<ProxyAccountEntity> switchedOff) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.fromIterable(enabled));
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.fromIterable(switchedOff));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();
        return service;
    }

    @Test
    void aDisabledOrSuspendedAccountThatPointsAtAPluginStillMakesItsProviderThePlugins() {
        AccountPoolService service = poolReading(List.of(),
            List.of(switchedOff(pluginAccount(1, "wb-off")),
                switchedOff(account(2, "or-off", "OpenRouter", "plugin://workbuddy/or-off/v1")),
                switchedOff(account(3, "net-off", "Ordinary", "https://relay.example/v1"))));

        assertThat(service.pluginBoundProviders()).containsExactlyInAnyOrder("workbuddy", "openrouter");
        assertThat(service.pluginOwnersOf("workbuddy")).containsExactly("workbuddy");
        assertThat(service.pluginOwnersOf("ordinary")).as("it does not point at a plugin").isEmpty();
    }

    @Test
    void theSwitchedOffAndTheCachedAccountsOfAProviderBothSayWhichPluginsItsAccountsPointAt() {
        AccountPoolService service = poolReading(List.of(pluginAccount(1, "wb-1")),
            List.of(switchedOff(account(2, "wb-off", "WorkBuddy", "plugin://other-plugin/wb-off/v1"))));

        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");
        assertThat(service.pluginOwnersOf("workbuddy")).containsExactlyInAnyOrder("workbuddy", "other-plugin");
    }

    @Test
    void theSwitchedOffAccountsAreReadAgainWithEveryLoadOfTheCacheAndAProviderIsLetGoWhenNoneIsLeft() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.empty());
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.just(switchedOff(pluginAccount(1, "wb-off"))), Flux.empty());
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).as("the account is gone, or enabled and edited away").isEmpty();
    }

    @Test
    void aReadOfTheSwitchedOffAccountsThatFailsKeepsWhatWasKnownAndDoesNotFailTheLoadOfTheCache() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(account(5, "net-1", "Ordinary", "https://relay.example/v1")));
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.just(switchedOff(pluginAccount(1, "wb-off"))),
            Flux.error(new IllegalStateException("table unavailable")));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();

        service.refreshCache().block();

        assertThat(service.pluginBoundProviders()).as("what the last good read said").containsExactly("workbuddy");
        assertThat(service.hasUsableAccount(account -> true)).as("the cache itself was loaded").isTrue();
    }

    @Test
    void anAccountSwitchedOffThroughThePoolKeepsItsProviderClaimedAtOnceAndEnablingItAgainDoesNotDropTheClaim() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        ProxyAccountEntity cached = pluginAccount(1, "wb-1");
        ProxyAccountEntity stored = pluginAccount(1, "wb-1");
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(cached));
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.empty());
        when(repository.findByAccountId("wb-1")).thenReturn(Mono.just(stored));
        when(repository.save(any(ProxyAccountEntity.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.suspend("wb-1", "AUTH_FAILED", "token revoked").block();

        assertThat(service.pluginBoundProviders()).as("the last account of the plugin is suspended: its vendor stays the plugin's")
            .containsExactly("workbuddy");
        assertThat(service.pluginOwnersOf("workbuddy")).containsExactly("workbuddy");

        service.resetState("wb-1").block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");
    }

    @Test
    void deletingASwitchedOffPluginAccountReleasesItsProviderAtOnce() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.empty());
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.just(switchedOff(pluginAccount(1, "wb-off"))));
        when(repository.deleteByAccountId("wb-off")).thenReturn(Mono.empty());
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.delete("wb-off").block();

        assertThat(service.pluginBoundProviders()).isEmpty();
        assertThat(service.pluginOwnersOf("workbuddy")).isEmpty();
    }

    @Test
    void forgettingTheCacheForgetsTheSwitchedOffAccountsToo() {
        AccountPoolService service = poolReading(List.of(), List.of(switchedOff(pluginAccount(1, "wb-off"))));
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.invalidateAllCaches();

        assertThat(service.pluginBoundProviders()).isEmpty();
        assertThat(service.pluginOwnersOf("workbuddy")).isEmpty();
    }

    @Test
    void whatWasForgottenStaysForgottenWhenTheNextReadOfTheSwitchedOffAccountsFails() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(account(5, "net-1", "Ordinary", "https://relay.example/v1")));
        when(repository.findSwitchedOffByKind()).thenReturn(Flux.just(switchedOff(pluginAccount(1, "wb-off"))),
            Flux.error(new IllegalStateException("table unavailable")));
        AccountPoolService service = new AccountPoolService(repository, null, new ProxyProperties());
        service.refreshCache().block();
        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");

        service.invalidateAllCaches();
        service.refreshCache().block();

        assertThat(service.pluginBoundProviders()).as("the accounts that were forgotten are not remembered by a read that failed").isEmpty();
        assertThat(service.pluginOwnersOf("workbuddy")).isEmpty();
    }

    @Test
    void aPoolThatNeverReadTheSwitchedOffAccountsKnowsOnlyTheCachedOnes() {
        // A repository that is not told what to answer returns no flux at all: nothing is known of the switched-off accounts.
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));

        assertThat(service.pluginBoundProviders()).containsExactly("workbuddy");
    }

    // ---- the owner of a Responses chain is never an account a plugin serves ----

    @Test
    void theOwnerOfAResponseChainIsNeverAnAccountAPluginServes() {
        ProxyAccountEntity official = account(2, "openai-main", "OpenAI", null);
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"), official);

        assertThatThrownBy(() -> service.selectOpenAiAccountByIdForPool("wb-1", null).block())
            .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.getCode()).isEqualTo("NO_AVAILABLE_ACCOUNT"));
        assertThat(service.selectOpenAiAccountByIdForPool("openai-main", null).block().getAccountId()).as("an ordinary owner still is one")
            .isEqualTo("openai-main");
    }

    @Test
    void thePluginAccountsAreInNoOtherPoolWhileTheVendorIsServed() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        AccountPoolService service = pool(false, pluginAccount(1, "wb-1"));

        assertThatThrownBy(() -> service.selectOpenAiCompatibleAccountForPool("key-1", null).block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.selectOpenAiAccountForPool("key-1", null).block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.selectKiroAccountForPool("key-1", null).block()).isInstanceOf(ApiException.class);
        assertThat(new ArrayList<>(asked)).isEmpty();
    }
}
