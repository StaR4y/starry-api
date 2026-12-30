package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;

/** The table of plugin-served upstreams: who registered what, what replaces and what refuses, revocation, and parallel use. */
@Timeout(60)
class PluginUpstreamHubTest {

    private final PluginUpstreamHub hub = new PluginUpstreamHub();

    private static PluginUpstream upstream() {
        return new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }
        };
    }

    private static ProxyAccountEntity account(String accountId, String provider, String baseUrl) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod("api-key");
        account.setBaseUrl(baseUrl);
        account.setEnabled(true);
        return account;
    }

    @Test
    void aNewHubServesNothingAndEveryLookupIsEmpty() {
        assertThat(hub.isEmpty()).isTrue();
        assertThat(hub.byOwner("workbuddy")).isEmpty();
        assertThat(hub.byVendor("WorkBuddy")).isEmpty();
        assertThat(hub.isVendor("WorkBuddy")).isFalse();
        assertThat(hub.byOwner(null)).isEmpty();
        assertThat(hub.byVendor(null)).isEmpty();
        assertThat(hub.byOwner(" ")).isEmpty();
    }

    @Test
    void registeredUpstreamIsFoundByOwnerAndByVendorWithoutRegardToCase() {
        PluginUpstream upstream = upstream();

        hub.register("workbuddy", " WorkBuddy ", upstream);

        assertThat(hub.isEmpty()).isFalse();
        PluginUpstreamHub.Entry entry = hub.byOwner("WorkBuddy").orElseThrow();
        assertThat(entry.owner()).isEqualTo("workbuddy");
        assertThat(entry.vendor()).as("as the plugin wrote it, without the blanks").isEqualTo("WorkBuddy");
        assertThat(entry.upstream()).isSameAs(upstream);
        assertThat(hub.byVendor("workbuddy").orElseThrow()).isEqualTo(entry);
        assertThat(hub.byVendor("  WORKBUDDY ").orElseThrow()).isEqualTo(entry);
        assertThat(hub.isVendor("WorkBuddy")).isTrue();
        assertThat(hub.isVendor("OpenRouter")).isFalse();
    }

    @Test
    void registeringAgainUnderTheSameOwnerReplacesWhatItRegisteredBefore() {
        PluginUpstream first = upstream();
        PluginUpstream second = upstream();
        hub.register("workbuddy", "WorkBuddy", first);

        hub.register("workbuddy", "WorkBuddy", second);

        assertThat(hub.byOwner("workbuddy").orElseThrow().upstream()).isSameAs(second);
        assertThat(hub.byVendor("WorkBuddy").orElseThrow().upstream()).isSameAs(second);
    }

    @Test
    void anOwnerThatChangesItsVendorFreesTheOldName() {
        hub.register("workbuddy", "WorkBuddy", upstream());

        hub.register("workbuddy", "Buddy", upstream());

        assertThat(hub.byVendor("WorkBuddy")).as("the name it left is free").isEmpty();
        assertThat(hub.byVendor("Buddy")).isPresent();
        hub.register("other", "WorkBuddy", upstream());
        assertThat(hub.byVendor("WorkBuddy").orElseThrow().owner()).isEqualTo("other");
    }

    @Test
    void aVendorAnotherPluginServesIsRefusedAndNothingChanges() {
        PluginUpstream first = upstream();
        hub.register("workbuddy", "WorkBuddy", first);

        assertThatThrownBy(() -> hub.register("impostor", "workbuddy", upstream())).isInstanceOf(IllegalStateException.class);

        assertThat(hub.byVendor("WorkBuddy").orElseThrow().upstream()).isSameAs(first);
        assertThat(hub.byOwner("impostor")).isEmpty();
        // A plugin that had its own upstream before keeps it when it asks for a name that is taken.
        hub.register("impostor", "Impostor", upstream());
        PluginUpstream impostor = hub.byOwner("impostor").orElseThrow().upstream();
        assertThatThrownBy(() -> hub.register("impostor", "WorkBuddy", upstream())).isInstanceOf(IllegalStateException.class);
        assertThat(hub.byOwner("impostor").orElseThrow().upstream()).isSameAs(impostor);
        assertThat(hub.byVendor("Impostor")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"OpenAI", "openai", "OpenAI-compatible", "Anthropic", "Claude", "Google", "Gemini", "DeepSeek",
        "Codex", "Kiro", "BuilderId", "Kiro Enterprise", "my-sso", "idc-team"})
    void aBuiltInProviderCanNotBeServedByAPlugin(String vendor) {
        assertThatThrownBy(() -> hub.register("workbuddy", vendor, upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThat(hub.isEmpty()).isTrue();
    }

    @Test
    void blankLongOrMissingArgumentsAreRefused() {
        assertThatThrownBy(() -> hub.register("workbuddy", " ", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("workbuddy", null, upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("workbuddy", "v".repeat(65), upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("workbuddy", "WorkBuddy", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register(null, "WorkBuddy", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("  ", "WorkBuddy", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("work buddy", "WorkBuddy", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("work/buddy", "WorkBuddy", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("a".repeat(81), "WorkBuddy", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThat(hub.isEmpty()).isTrue();

        hub.register("workbuddy", "v".repeat(64), upstream());
        assertThat(hub.byVendor("v".repeat(64))).as("64 characters are allowed").isPresent();
    }

    @Test
    void revokingAnOwnerDropsOnlyWhatItRegisteredAndFreesItsVendor() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("other-plugin", "Other", upstream());

        hub.revoke("WorkBuddy");

        assertThat(hub.byOwner("workbuddy")).isEmpty();
        assertThat(hub.byVendor("WorkBuddy")).isEmpty();
        assertThat(hub.isVendor("WorkBuddy")).isFalse();
        assertThat(hub.byOwner("other-plugin")).isPresent();
        assertThat(hub.byVendor("Other")).isPresent();
        hub.register("someone-else", "WorkBuddy", upstream());
        assertThat(hub.byVendor("WorkBuddy").orElseThrow().owner()).isEqualTo("someone-else");
    }

    @Test
    void revokingTwiceOrRevokingNobodyChangesNothing() {
        hub.register("workbuddy", "WorkBuddy", upstream());

        hub.revoke("never-registered");
        hub.revoke(null);
        hub.revoke("  ");
        hub.revoke("workbuddy");
        hub.revoke("workbuddy");

        assertThat(hub.isEmpty()).isTrue();
    }

    @Test
    void unregisteringAnUpstreamDropsItWhereverItIsRegisteredAndOnlyThatOne() {
        PluginUpstream kept = upstream();
        PluginUpstream dropped = upstream();
        hub.register("kept", "Kept", kept);
        hub.register("dropped", "Dropped", dropped);

        hub.unregister(upstream());
        hub.unregister(null);
        assertThat(hub.byOwner("dropped")).isPresent();

        hub.unregister(dropped);

        assertThat(hub.byOwner("dropped")).isEmpty();
        assertThat(hub.byVendor("Dropped")).isEmpty();
        assertThat(hub.byOwner("kept").orElseThrow().upstream()).isSameAs(kept);
    }

    @Test
    void aVendorIsRememberedForAsLongAsTheProcessRunsWhatEverBecomesOfItsPlugin() {
        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(hub.hasEverRegistered("WorkBuddy")).isFalse();
        PluginUpstream upstream = upstream();

        hub.register("workbuddy", " WorkBuddy ", upstream);

        assertThat(hub.hasEverRegistered()).isTrue();
        assertThat(hub.hasEverRegistered("WorkBuddy")).isTrue();
        assertThat(hub.hasEverRegistered("  WORKBUDDY ")).as("case and blanks do not count").isTrue();
        assertThat(hub.hasEverRegistered("Other")).isFalse();
        assertThat(hub.hasEverRegistered((String) null)).isFalse();

        hub.unregister(upstream);
        assertThat(hub.isVendor("WorkBuddy")).as("nothing serves it now").isFalse();
        assertThat(hub.hasEverRegistered("WorkBuddy")).as("but it was a plugin's").isTrue();

        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.revoke("workbuddy");
        assertThat(hub.isVendor("WorkBuddy")).isFalse();
        assertThat(hub.hasEverRegistered("WorkBuddy")).isTrue();
        assertThat(hub.hasEverRegistered()).isTrue();
    }

    @Test
    void aPluginThatChangesItsVendorLeavesTheOldNameRememberedToo() {
        hub.register("workbuddy", "WorkBuddy", upstream());

        hub.register("workbuddy", "Buddy", upstream());

        assertThat(hub.isVendor("WorkBuddy")).isFalse();
        assertThat(hub.hasEverRegistered("WorkBuddy")).isTrue();
        assertThat(hub.hasEverRegistered("Buddy")).isTrue();
    }

    @Test
    void aRegistrationThatIsRefusedRemembersNothing() {
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThatThrownBy(() -> hub.register("impostor", "WorkBuddy", upstream())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> hub.register("workbuddy", "OpenAI", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("other", "NeverRegistered", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("bad owner", "NeverRegistered", upstream())).isInstanceOf(IllegalArgumentException.class);

        assertThat(hub.hasEverRegistered("OpenAI")).isFalse();
        assertThat(hub.hasEverRegistered("NeverRegistered")).isFalse();
        assertThat(hub.hasEverRegistered("WorkBuddy")).isTrue();
    }

    @Test
    void accountsAreServedWhenTheyAreThePluginsOwnAndThePluginSaysSo() {
        List<String> asked = new ArrayList<>();
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                asked.add(accountId + "|" + model);
                return !accountId.equals("wb-closed");
            }
        });
        var serving = hub.servingAccounts("WorkBuddy", "  WorkBuddy-GLM-5.2 ");

        assertThat(serving.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isTrue();
        assertThat(serving.test(account("wb-2", "workbuddy", "PLUGIN://workbuddy/wb-2/v1"))).as("provider and scheme in any case").isTrue();
        assertThat(serving.test(account("wb-closed", "WorkBuddy", "plugin://workbuddy/wb-closed/v1"))).as("the plugin says no").isFalse();
        assertThat(serving.test(account("net-1", "WorkBuddy", "https://example.com/v1"))).as("not bound to a plugin").isFalse();
        assertThat(serving.test(account("wb-3", "OpenRouter", "plugin://workbuddy/wb-3/v1"))).as("another vendor's account").isFalse();
        assertThat(serving.test(null)).isFalse();
        assertThat(asked).as("the plugin is asked for its own accounts only, with the model trimmed and in lower case")
            .containsExactly("wb-1|workbuddy-glm-5.2", "wb-2|workbuddy-glm-5.2", "wb-closed|workbuddy-glm-5.2");
    }

    @Test
    void aPluginThatThrowsServesNothingAndTheSelectionSurvivesIt() {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }

            @Override
            public boolean serves(String accountId, String model) {
                throw new IllegalStateException("secret token sk-1234");
            }
        });
        var serving = hub.servingAccounts("WorkBuddy", "workbuddy-x");

        assertThat(serving.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isFalse();
        assertThat(serving.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isFalse();
    }

    @Test
    void anAccountOfTheVendorIsServedOnlyWhenItsBaseUrlNamesThePluginThatServesTheVendor() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("other-plugin", "Other", upstream());
        var serving = hub.servingAccounts("WorkBuddy", "workbuddy-x");

        assertThat(serving.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isTrue();
        assertThat(serving.test(account("wb-2", "WorkBuddy", "PLUGIN://WorkBuddy/wb-2/v1"))).as("the owner in any case").isTrue();
        assertThat(serving.test(account("wb-3", "WorkBuddy", " plugin://workbuddy/wb-3/v1"))).as("blanks in front").isTrue();
        assertThat(serving.test(account("x-1", "WorkBuddy", "plugin://other-plugin/x-1/v1")))
            .as("the vendor's name and another plugin's URL: the prompt of WorkBuddy's models is not for a plugin that did not register it").isFalse();
        assertThat(serving.test(account("x-2", "WorkBuddy", "plugin://nobody/x-2/v1"))).as("a plugin that does not exist").isFalse();
        assertThat(serving.test(account("x-3", "WorkBuddy", "plugin:///x-3/v1"))).as("no owner at all").isFalse();
        assertThat(hub.servingAccounts("Other", "m").test(account("x-1", "Other", "plugin://other-plugin/x-1/v1"))).isTrue();
        assertThat(hub.servingAccounts("Other", "m").test(account("wb-1", "Other", "plugin://workbuddy/wb-1/v1")))
            .as("and the other way round").isFalse();
    }

    @Test
    void thePluginsThatHaveRegisteredAreRememberedByOwnerWhateverVendorTheyServedAndWhateverBecameOfThem() {
        assertThat(hub.hasEverRegisteredOwner("workbuddy")).isFalse();
        assertThat(hub.hasEverRegisteredOwner(null)).isFalse();
        assertThat(hub.hasEverRegisteredOwner(" ")).isFalse();
        assertThat(hub.hasEverRegisteredOwner("")).isFalse();

        PluginUpstream running = upstream();
        hub.register("workbuddy", "WorkBuddy", running);
        hub.register("other-plugin", "Other", upstream());

        assertThat(hub.hasEverRegisteredOwner("workbuddy")).isTrue();
        assertThat(hub.hasEverRegisteredOwner(" WorkBuddy ")).as("any case, any blanks").isTrue();
        hub.unregister(running);
        hub.revoke("other-plugin");
        assertThat(hub.hasEverRegisteredOwner("workbuddy")).as("stopped").isTrue();
        assertThat(hub.hasEverRegisteredOwner("other-plugin")).as("revoked").isTrue();
        assertThat(hub.hasEverRegisteredOwner("never-ran")).isFalse();
        assertThatThrownBy(() -> hub.register(" ", "V", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThat(hub.hasEverRegisteredOwner(" ")).as("a registration that is refused remembers nothing").isFalse();
    }

    private static List<Throwable> whatBrokenPluginCodeThrows() {
        return List.of(new NoClassDefFoundError("dev/starry/workbuddy/ModelCache"), new AbstractMethodError("serves"),
            new StackOverflowError(), new AssertionError("broken invariant sk-1234"), new IllegalStateException("secret token sk-1234"),
            new IncompatibleClassChangeError("changed"), new ClassFormatError("bad"));
    }

    @Test
    void whateverServesThrowsTheAccountIsNotServedAndTheSelectionAndOtherVendorsAreUntouched() {
        for (Throwable thrown : whatBrokenPluginCodeThrows()) {
            PluginUpstreamHub contained = new PluginUpstreamHub();
            contained.register("broken", "Broken", new PluginUpstream() {
                @Override
                public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                    return Flux.empty();
                }

                @Override
                public boolean serves(String accountId, String model) {
                    if (thrown instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw (Error) thrown;
                }
            });
            contained.register("healthy", "Healthy", upstream());

            assertThat(contained.servingAccounts("Broken", "m").test(account("b-1", "Broken", "plugin://broken/b-1/v1")))
                .as(thrown.getClass().getSimpleName()).isFalse();
            assertThat(contained.servingAccounts("Healthy", "m").test(account("h-1", "Healthy", "plugin://healthy/h-1/v1")))
                .as("another vendor's plugin is asked as before").isTrue();
        }
    }

    @Test
    void aPluginWhoseServesFailsIsLoggedOncePerMinuteByItsClassAloneAndEachPluginIsLoggedOnItsOwn() {
        ch.qos.logback.classic.Logger hubLog = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PluginUpstreamHub.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged = new ch.qos.logback.core.read.ListAppender<>();
        logged.start();
        hubLog.addAppender(logged);
        try {
            PluginUpstream failing = new PluginUpstream() {
                @Override
                public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                    return Flux.empty();
                }

                @Override
                public boolean serves(String accountId, String model) {
                    throw new NoClassDefFoundError("dev/starry/secret-vendor/TokenCache sk-1234");
                }
            };
            hub.register("first", "First", failing);
            hub.register("second", "Second", failing);
            var first = hub.servingAccounts("First", "m");
            var second = hub.servingAccounts("Second", "m");

            for (int round = 0; round < 5; round++) {
                first.test(account("f-1", "First", "plugin://first/f-1/v1"));
            }
            second.test(account("s-1", "Second", "plugin://second/s-1/v1"));
            second.test(account("s-1", "Second", "plugin://second/s-1/v1"));

            List<String> warnings = logged.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("serves"))
                .toList();
            assertThat(warnings).as("one for each plugin, not one per call and not one for the hub").hasSize(2);
            assertThat(warnings.get(0)).contains("first").contains("java.lang.NoClassDefFoundError");
            assertThat(warnings.get(1)).contains("second");
            assertThat(warnings).allSatisfy(message -> assertThat(message).doesNotContain("secret-vendor", "TokenCache", "sk-1234"));
        } finally {
            hubLog.detachAppender(logged);
        }
    }

    // ---- the prefix of the ids of a vendor's models ----

    @Test
    void aPrefixIsKeptInLowerCaseAndClaimsTheIdsThatStartWithItWhetherOrNotThePluginRunsAnyMore() {
        PluginUpstream running = upstream();
        hub.register("workbuddy", " WorkBuddy ", "  WorkBuddy-  ", running);

        assertThat(hub.vendorByModelPrefix("workbuddy-glm-9")).contains("WorkBuddy");
        assertThat(hub.vendorByModelPrefix("  WORKBUDDY-GLM-9 ")).contains("WorkBuddy");
        assertThat(hub.vendorByModelPrefix("workbuddy-")).as("the prefix itself").contains("WorkBuddy");
        assertThat(hub.vendorByModelPrefix("someone/workbuddy-glm-9")).as("by what follows the last slash too").contains("WorkBuddy");
        assertThat(hub.vendorByModelPrefix("workbuddy")).isEmpty();
        assertThat(hub.vendorByModelPrefix("xworkbuddy-glm-9")).isEmpty();
        assertThat(hub.vendorByModelPrefix("workbuddy/glm-9")).isEmpty();
        assertThat(hub.vendorByModelPrefix(null)).isEmpty();
        assertThat(hub.vendorByModelPrefix(" ")).isEmpty();

        hub.unregister(running);
        assertThat(hub.vendorByModelPrefix("workbuddy-glm-9")).as("unregistered").contains("WorkBuddy");
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.revoke("workbuddy");
        assertThat(hub.vendorByModelPrefix("workbuddy-glm-9")).as("revoked").contains("WorkBuddy");
        assertThat(hub.isEmpty()).isTrue();
    }

    @Test
    void theThreeArgumentRegistrationDeclaresNoPrefixAndSoDoAnEmptyOneAndABlankOne() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("blank", "Blank", "   ", upstream());
        hub.register("empty", "Empty", "", upstream());
        hub.register("none", "None", null, upstream());

        for (String id : List.of("workbuddy-1", "blank-1", "empty-1", "none-1", "1", "-")) {
            assertThat(hub.vendorByModelPrefix(id)).as(id).isEmpty();
        }
        assertThat(hub.byOwner("workbuddy")).isPresent();
        assertThat(hub.byOwner("none")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"work buddy-", "workbuddy-*", "work\nbuddy-", "w\u00f6rkbuddy-", "workbuddy@", "workbuddy#", "workbuddy%", "workbuddy\\",
        "workbuddy?", "workbuddy=", "workbuddy+", "workbuddy,", "workbuddy;", "workbuddy'", "workbuddy(", "workbuddy|"})
    void aPrefixThatIsNotMadeOfTheCharactersOfAModelIdIsRefusedAndNothingIsRegistered(String prefix) {
        assertThatThrownBy(() -> hub.register("workbuddy", "WorkBuddy", prefix, upstream())).isInstanceOf(IllegalArgumentException.class);

        assertThat(hub.isEmpty()).isTrue();
        assertThat(hub.hasEverRegistered()).isFalse();
        assertThat(hub.hasEverRegisteredOwner("workbuddy")).isFalse();
        assertThat(hub.vendorByModelPrefix("workbuddy")).isEmpty();
    }

    @Test
    void aPrefixOfSixtyFiveCharactersIsRefusedAndOneOfSixtyFourIsNot() {
        assertThatThrownBy(() -> hub.register("workbuddy", "WorkBuddy", "a".repeat(65), upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThat(hub.isEmpty()).isTrue();

        hub.register("workbuddy", "WorkBuddy", "A".repeat(64), upstream());
        hub.register("punctuation", "Punctuation", "a.b_c~d:e/f-9", upstream());

        assertThat(hub.vendorByModelPrefix("a".repeat(64) + "x")).contains("WorkBuddy");
        assertThat(hub.vendorByModelPrefix("A.B_C~D:E/F-9x")).contains("Punctuation");
    }

    @Test
    void aPrefixAnotherPluginClaimedIsRefusedAndTheRegistrationLeavesNothingBehind() {
        PluginUpstream mine = upstream();
        hub.register("workbuddy", "WorkBuddy", "wb-", mine);

        assertThatThrownBy(() -> hub.register("other", "Other", " WB- ", upstream())).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already claimed");

        assertThat(hub.byOwner("other")).isEmpty();
        assertThat(hub.byVendor("Other")).isEmpty();
        assertThat(hub.hasEverRegistered("Other")).isFalse();
        assertThat(hub.hasEverRegisteredOwner("other")).isFalse();
        assertThat(hub.vendorByModelPrefix("wb-1")).as("still the first plugin's").contains("WorkBuddy");
        assertThat(hub.byOwner("workbuddy").orElseThrow().upstream()).isSameAs(mine);
    }

    @Test
    void aRegistrationRefusedForItsVendorLeavesNoPrefixBehindEither() {
        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThatThrownBy(() -> hub.register("other", "WorkBuddy", "other-", upstream())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> hub.register("other", "OpenAI", "other-", upstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("other", "Other", "other-", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hub.register("bad owner", "Other", "other-", upstream())).isInstanceOf(IllegalArgumentException.class);

        assertThat(hub.vendorByModelPrefix("other-1")).isEmpty();
        hub.register("other", "Other", "other-", upstream());
        assertThat(hub.vendorByModelPrefix("other-1")).as("and it is free for whoever can have it").contains("Other");
    }

    @Test
    void thePluginThatClaimedAPrefixMayClaimItAgainAndMayMoveItToAnotherVendor() {
        hub.register("workbuddy", "WorkBuddy", "wb-", upstream());
        hub.register("workbuddy", "WorkBuddy", "wb-", upstream());
        assertThat(hub.vendorByModelPrefix("wb-1")).contains("WorkBuddy");

        hub.register("workbuddy", "WorkBuddy2", "wb-", upstream());

        assertThat(hub.vendorByModelPrefix("wb-1")).as("the prefix goes with the plugin's current vendor").contains("WorkBuddy2");
    }

    @Test
    void aPluginKeepsEveryPrefixItClaimedAndCanClaimOnlyAFixedNumberOfThem() {
        for (int index = 0; index < PluginUpstreamHub.MAX_PREFIXES_PER_OWNER; index++) {
            hub.register("workbuddy", "WorkBuddy", "p" + index + "-", upstream());
        }
        for (int index = 0; index < PluginUpstreamHub.MAX_PREFIXES_PER_OWNER; index++) {
            assertThat(hub.vendorByModelPrefix("p" + index + "-x")).as("p%d-", index).contains("WorkBuddy");
        }

        assertThatThrownBy(() -> hub.register("workbuddy", "WorkBuddy", "one-too-many-", upstream())).isInstanceOf(IllegalStateException.class);

        assertThat(hub.vendorByModelPrefix("one-too-many-x")).isEmpty();
        hub.register("workbuddy", "WorkBuddy", "p0-", upstream());
        hub.register("workbuddy", "WorkBuddy", upstream());
        hub.register("other", "Other", "other-", upstream());
        assertThat(hub.vendorByModelPrefix("other-x")).as("another plugin has its own allowance").contains("Other");
    }

    @Test
    void ofSeveralPrefixesTheLongestThatTheIdStartsWithDecides() {
        hub.register("wb", "WB", "wb-", upstream());
        hub.register("wbpro", "WBPro", "wb-pro-", upstream());
        hub.register("wbprox", "WBProX", "wb-pro-x-", upstream());

        assertThat(hub.vendorByModelPrefix("wb-1")).contains("WB");
        assertThat(hub.vendorByModelPrefix("wb-pro-1")).contains("WBPro");
        assertThat(hub.vendorByModelPrefix("wb-pro-x-1")).contains("WBProX");
        assertThat(hub.vendorByModelPrefix("wb-pro")).as("shorter than the longer prefix").contains("WB");
    }

    @Test
    void readingAPrefixWhereNoneWasDeclaredLooksAtNothing() {
        assertThat(hub.vendorByModelPrefix("anything")).isEmpty();
        hub.register("workbuddy", "WorkBuddy", upstream());
        assertThat(hub.vendorByModelPrefix("anything")).isEmpty();
    }

    // ---- how a revocation is told in the log: a normal one is a note, one after the stop callback is a warning ----

    private List<ch.qos.logback.classic.spi.ILoggingEvent> revocationsLoggedBy(Runnable action) {
        ch.qos.logback.classic.Logger hubLog = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PluginUpstreamHub.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged = new ch.qos.logback.core.read.ListAppender<>();
        logged.start();
        hubLog.addAppender(logged);
        try {
            action.run();
            return logged.list.stream().filter(event -> event.getFormattedMessage().contains("revoked")).toList();
        } finally {
            hubLog.detachAppender(logged);
        }
    }

    @Test
    void aRevocationBeforeTheStopCallbackIsOnlyANoteAndOneAfterItThatStillRemovesSomethingIsAWarning() {
        List<ch.qos.logback.classic.spi.ILoggingEvent> events = revocationsLoggedBy(() -> {
            hub.register("workbuddy", "WorkBuddy", upstream());
            hub.revoke("workbuddy", false);
            hub.revoke("workbuddy", true);
            hub.register("workbuddy", "WorkBuddy", upstream());
            hub.revoke("workbuddy", true);
        });

        assertThat(events).as("the second revocation found nothing and says nothing").hasSize(2);
        assertThat(events.get(0).getLevel()).isEqualTo(ch.qos.logback.classic.Level.INFO);
        assertThat(events.get(0).getFormattedMessage()).contains("workbuddy");
        assertThat(events.get(1).getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
        assertThat(events.get(1).getFormattedMessage()).contains("workbuddy").contains("still registered");
    }

    @Test
    void theRevocationTheRegistryInterfaceOffersIsTheNormalOne() {
        List<ch.qos.logback.classic.spi.ILoggingEvent> events = revocationsLoggedBy(() -> {
            hub.register("workbuddy", "WorkBuddy", upstream());
            ((tech.starryapi.proxy.PluginUpstreamRegistry) hub).revoke("workbuddy");
            ((tech.starryapi.proxy.PluginUpstreamRegistry) hub).revoke("workbuddy");
            ((tech.starryapi.proxy.PluginUpstreamRegistry) hub).revoke(" ");
            ((tech.starryapi.proxy.PluginUpstreamRegistry) hub).revoke(null);
        });

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().getLevel()).isEqualTo(ch.qos.logback.classic.Level.INFO);
    }

    // ---- how long a registration lasts, and the calls into the plugin ----

    @Test
    void aRegistrationLastsUntilItIsRevokedUnregisteredOrReplacedAndNoLonger() {
        PluginUpstream first = upstream();
        hub.register("workbuddy", "WorkBuddy", first);
        PluginUpstreamHub.Lifetime firstLife = hub.byOwner("workbuddy").orElseThrow().lifetime();
        hub.register("other", "Other", upstream());
        PluginUpstreamHub.Lifetime otherLife = hub.byOwner("other").orElseThrow().lifetime();
        assertThat(firstLife.isOver()).isFalse();
        assertThat(otherLife.isOver()).isFalse();

        hub.register("workbuddy", "WorkBuddy", upstream());

        assertThat(firstLife.isOver()).as("replaced").isTrue();
        assertThat(firstLife.whenOver().block(java.time.Duration.ofSeconds(10))).as("it says so to whoever waits for it").isNull();
        assertThat(hub.byOwner("workbuddy").orElseThrow().lifetime().isOver()).as("the new registration is a new life").isFalse();
        assertThat(otherLife.isOver()).as("nobody else's").isFalse();

        PluginUpstreamHub.Lifetime secondLife = hub.byOwner("workbuddy").orElseThrow().lifetime();
        hub.revoke("WORKBUDDY");
        assertThat(secondLife.isOver()).as("revoked").isTrue();

        PluginUpstream third = upstream();
        hub.register("workbuddy", "WorkBuddy", third);
        PluginUpstreamHub.Lifetime thirdLife = hub.byOwner("workbuddy").orElseThrow().lifetime();
        hub.unregister(third);
        assertThat(thirdLife.isOver()).as("unregistered").isTrue();
        assertThat(otherLife.isOver()).isFalse();
    }

    @Test
    void aLifetimeThatIsOverCompletesForALateListenerToo() {
        hub.register("workbuddy", "WorkBuddy", upstream());
        PluginUpstreamHub.Lifetime life = hub.byOwner("workbuddy").orElseThrow().lifetime();
        hub.revoke("workbuddy");

        assertThat(life.whenOver().block(java.time.Duration.ofSeconds(10))).isNull();
        assertThat(life.whenOver().block(java.time.Duration.ofSeconds(10))).isNull();
    }

    @Test
    void theEndOfARegistrationIsHandedToAnotherThreadThanTheOneThatEndedIt() throws Exception {
        hub.register("workbuddy", "WorkBuddy", upstream());
        PluginUpstreamHub.Lifetime life = hub.byOwner("workbuddy").orElseThrow().lifetime();
        java.util.concurrent.atomic.AtomicReference<String> listener = new java.util.concurrent.atomic.AtomicReference<>();
        CountDownLatch heard = new CountDownLatch(1);
        life.whenOver().subscribe(null, null, () -> {
            listener.set(Thread.currentThread().getName());
            heard.countDown();
        });

        hub.revoke("workbuddy");

        assertThat(heard.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(listener.get()).as("what a plugin does when its call is cancelled does not run on the thread that revokes it")
            .isNotEqualTo(Thread.currentThread().getName()).startsWith("boundedElastic");
    }

    @Test
    void callsIntoAPluginAreCountedByOwnerAndEndOnce() throws Exception {
        assertThat(hub.callsInFlight("workbuddy")).isZero();
        assertThat(hub.awaitNoCalls("workbuddy", java.time.Duration.ZERO)).as("nothing was ever started").isTrue();

        PluginUpstreamHub.Call first = hub.startCall("workbuddy");
        PluginUpstreamHub.Call second = hub.startCall("WorkBuddy");
        PluginUpstreamHub.Call other = hub.startCall("other");

        assertThat(hub.callsInFlight("workbuddy")).as("any case of the owner").isEqualTo(2);
        assertThat(hub.callsInFlight("other")).isEqualTo(1);
        first.end();
        first.end();
        assertThat(hub.callsInFlight("workbuddy")).as("ending twice is ending once").isEqualTo(1);
        assertThat(hub.awaitNoCalls("workbuddy", java.time.Duration.ofMillis(50))).as("one is still open").isFalse();
        second.end();
        assertThat(hub.awaitNoCalls("workbuddy", java.time.Duration.ofMillis(50))).isTrue();
        assertThat(hub.callsInFlight("other")).isEqualTo(1);
        other.end();
    }

    @Test
    void waitingForCallsReturnsAsSoonAsTheLastOneEnds() throws Exception {
        PluginUpstreamHub.Call call = hub.startCall("workbuddy");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Long> waited = pool.submit(() -> {
                long start = System.nanoTime();
                boolean drained = hub.awaitNoCalls("workbuddy", java.time.Duration.ofSeconds(20));
                assertThat(drained).isTrue();
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            });
            Thread.sleep(150);
            call.end();

            assertThat(waited.get(10, TimeUnit.SECONDS)).as("it did not wait out its 20 s").isLessThan(5_000L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void waitingForCallsThatNeverEndGivesUpAtTheTimeout() throws Exception {
        hub.startCall("workbuddy");

        long start = System.nanoTime();
        boolean drained = hub.awaitNoCalls("workbuddy", java.time.Duration.ofMillis(200));

        assertThat(drained).isFalse();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(150L, 5_000L);
    }

    @Test
    void noPluginMeansNoAccountIsServed() {
        var serving = hub.servingAccounts("WorkBuddy", "workbuddy-x");
        assertThat(serving.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isFalse();

        hub.register("workbuddy", "WorkBuddy", upstream());
        var live = hub.servingAccounts("WorkBuddy", "workbuddy-x");
        assertThat(live.test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"))).isTrue();
        hub.revoke("workbuddy");
        assertThat(hub.servingAccounts("WorkBuddy", "workbuddy-x").test(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1")))
            .as("a stopped plugin serves nothing").isFalse();
    }

    @Test
    void parallelRegistrationAndRevocationLeaveALookupThatAgreesWithItself() throws Exception {
        int plugins = 24;
        int rounds = 200;
        ExecutorService pool = Executors.newFixedThreadPool(plugins + 4);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> work = new ArrayList<>();
            for (int index = 0; index < plugins; index++) {
                String owner = "plugin-" + index;
                String vendor = "Vendor" + index;
                int last = index;
                work.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < rounds; round++) {
                        hub.register(owner, vendor, upstream());
                        hub.revoke(owner);
                    }
                    // The last word of every plugin is a registration, except for the even ones, which end revoked.
                    hub.register(owner, vendor, upstream());
                    if (last % 2 == 0) {
                        hub.revoke(owner);
                    }
                    return null;
                }));
            }
            for (int reader = 0; reader < 4; reader++) {
                work.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < rounds * 10; round++) {
                        for (int index = 0; index < plugins; index++) {
                            // Reads never wait for a write and never see it half done: they do not fail while the table changes.
                            hub.byOwner("plugin-" + index);
                            hub.byVendor("Vendor" + index);
                            hub.isEmpty();
                            hub.servingAccounts("Vendor" + index, "model").test(account("a", "Vendor" + index, "plugin://x/a/v1"));
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : work) {
                future.get(50, TimeUnit.SECONDS);
            }
            for (int index = 0; index < plugins; index++) {
                boolean registered = index % 2 != 0;
                assertThat(hub.byOwner("plugin-" + index).isPresent()).as("owner %d", index).isEqualTo(registered);
                assertThat(hub.byVendor("Vendor" + index).isPresent()).as("vendor %d", index).isEqualTo(registered);
                assertThat(hub.hasEverRegistered("Vendor" + index)).as("every vendor was registered, whoever lost it again %d", index).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ofManyPluginsAskingForTheSameVendorAtOnceExactlyOneGetsIt() throws Exception {
        int contenders = 16;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            for (int attempt = 0; attempt < 50; attempt++) {
                PluginUpstreamHub contested = new PluginUpstreamHub();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int index = 0; index < contenders; index++) {
                    String owner = "contender-" + index;
                    results.add(pool.submit(() -> {
                        start.await();
                        try {
                            contested.register(owner, "Shared", upstream());
                            return true;
                        } catch (IllegalStateException refused) {
                            return false;
                        }
                    }));
                }
                start.countDown();
                int winners = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        winners++;
                    }
                }
                assertThat(winners).as("attempt %d", attempt).isEqualTo(1);
                String winner = contested.byVendor("Shared").orElseThrow().owner();
                assertThat(contested.byOwner(winner)).isPresent();
                for (int index = 0; index < contenders; index++) {
                    if (!("contender-" + index).equals(winner)) {
                        assertThat(contested.byOwner("contender-" + index)).isEmpty();
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
