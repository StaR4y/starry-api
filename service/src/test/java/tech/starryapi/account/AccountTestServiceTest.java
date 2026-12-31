package tech.starryapi.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.Exceptions;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.platform.anthropic.AnthropicUpstreamClient;
import tech.starryapi.platform.core.PlatformCompletionResult;
import tech.starryapi.platform.openai.OpenAiAccountTestClient;
import tech.starryapi.platform.kiro.KiroPayloadFactory;
import tech.starryapi.platform.kiro.KiroUpstreamClient;
import tech.starryapi.platform.core.PlatformUsage;
import tech.starryapi.platform.upstream.UpstreamException;
import tech.starryapi.sourcetier.SourceTierRegistry;
import tech.starryapi.sourcetier.SourceTierSnapshot;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class AccountTestServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final DefaultModelCatalogProvider modelCatalog = new DefaultModelCatalogProvider();

    @Test
    void testsAccountsWithLightweightUpstreamCall() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("simple-task")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("kiro-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "simple-task", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.total()).isEqualTo(1);
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> {
                assertThat(item.accountId()).isEqualTo("kiro-main");
                assertThat(item.status()).isEqualTo("SUCCESS");
                assertThat(item.statusCode()).isEqualTo(200);
            });

        ArgumentCaptor<ObjectNode> payloadCaptor = ArgumentCaptor.forClass(ObjectNode.class);
        verify(upstreamClient).complete(eq(account), payloadCaptor.capture(), eq("simple-task"));
        assertThat(payloadCaptor.getValue()
            .path("conversationState")
            .path("currentMessage")
            .path("userInputMessage")
            .path("origin")
            .asString("")).isEqualTo("AI_EDITOR");
    }

    @Test
    void skipsAccountsWithoutAccessToken() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);

        when(repository.findAll()).thenReturn(Flux.just(account("empty", "")));

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, null, null, 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.skipped()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> {
                assertThat(item.status()).isEqualTo("SKIPPED");
                assertThat(item.message()).isEqualTo("Access token is empty");
            });
        verifyNoInteractions(upstreamClient, openAiAccountTestClient, accountPoolService);
    }

    @Test
    void testsOpenAiAccountsWithOpenAiTestClient() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = openAiAccount("openai-main", "sk-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("gpt-5.5"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("openai-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> {
                assertThat(item.accountId()).isEqualTo("openai-main");
                assertThat(item.model()).isEqualTo("gpt-5.5");
                assertThat(item.status()).isEqualTo("SUCCESS");
            });
        verify(openAiAccountTestClient).test(eq(account), eq("gpt-5.5"), eq("ping"));
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void testsDeepSeekAccountsWithOfficialDefaultModel() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = deepSeekAccount("deepseek-main", "sk-deepseek-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("deepseek-v4-flash"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("deepseek-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("deepseek-v4-flash"));
        verify(openAiAccountTestClient).test(eq(account), eq("deepseek-v4-flash"), eq("ping"));
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void testsDeepSeekAccountsWithCanonicalStarryModel() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = deepSeekAccount("deepseek-main", "sk-deepseek-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("deepseek-v4-pro"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("deepseek-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(
                null,
                true,
                "starry/deepseek-v4-pro",
                "ping",
                1,
                false
            ))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("deepseek-v4-pro"));
        verify(openAiAccountTestClient).test(eq(account), eq("deepseek-v4-pro"), eq("ping"));
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void deepSeekRateLimitDoesNotMarkAccountQuotaExhausted() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = deepSeekAccount("deepseek-main", "sk-deepseek-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("deepseek-v4-flash"), eq("ping")))
            .thenReturn(Mono.error(new UpstreamException(429, "rate limited", true)));
        when(accountPoolService.recordTestFailure(
            eq("deepseek-main"),
            eq(AccountPoolService.UpstreamErrorType.RECOVERABLE),
            eq(429),
            eq("rate limited"),
            eq(true),
            eq(false)
        )).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.failed()).isEqualTo(1);
        verify(accountPoolService).recordTestFailure(
            eq("deepseek-main"),
            eq(AccountPoolService.UpstreamErrorType.RECOVERABLE),
            eq(429),
            eq("rate limited"),
            eq(true),
            eq(false)
        );
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void testsAnthropicApiKeyAccountsWithAnthropicClient() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        AnthropicUpstreamClient anthropicUpstreamClient = mock(AnthropicUpstreamClient.class);
        ProxyAccountEntity account = anthropicAccount("anthropic-main", "sk-ant-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(anthropicUpstreamClient.testClaudeCode(eq(account), eq("claude-sonnet-4-5-20250929")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("anthropic-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            anthropicUpstreamClient
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> {
                assertThat(item.accountId()).isEqualTo("anthropic-main");
                assertThat(item.model()).isEqualTo("claude-sonnet-4-5-20250929");
                assertThat(item.status()).isEqualTo("SUCCESS");
            });
        verify(anthropicUpstreamClient).testClaudeCode(eq(account), eq("claude-sonnet-4-5-20250929"));
        verifyNoInteractions(upstreamClient, openAiAccountTestClient);
    }

    @Test
    void resolvesAnthropicCatalogAliasesBeforeTestingApiKeyAccounts() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        AnthropicUpstreamClient anthropicUpstreamClient = mock(AnthropicUpstreamClient.class);
        ProxyAccountEntity account = anthropicAccount("anthropic-main", "sk-ant-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(anthropicUpstreamClient.testClaudeCode(eq(account), eq("claude-opus-4-8")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("anthropic-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            anthropicUpstreamClient
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "anthropic/claude-opus-4-8", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("claude-opus-4-8"));
        verify(anthropicUpstreamClient).testClaudeCode(eq(account), eq("claude-opus-4-8"));
        verifyNoInteractions(upstreamClient, openAiAccountTestClient);
    }

    @Test
    void updatesAccountStatusWhenRequestedAfterSuccessfulTest() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("simple-task")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("kiro-main"), eq(0L), eq(true))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "simple-task", "ping", 1, true))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        verify(accountPoolService).recordTestSuccess(eq("kiro-main"), eq(0L), eq(true));
    }

    @Test
    void testsDisabledAccountWhenUpdatingStatusAndRestoresOnSuccess() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");
        account.setEnabled(false);
        account.setSuspendedAt(Instant.parse("2026-06-07T07:00:00Z"));
        account.setQuotaExhaustedAt(Instant.parse("2026-06-07T07:00:00Z"));

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("simple-task")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("kiro-main"), eq(0L), eq(true))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "simple-task", "ping", 1, true))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        verify(upstreamClient).complete(eq(account), any(ObjectNode.class), eq("simple-task"));
        verify(accountPoolService).recordTestSuccess(eq("kiro-main"), eq(0L), eq(true));
    }

    @Test
    void skipsDisabledAccountWhenStatusUpdateIsDisabled() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");
        account.setEnabled(false);

        when(repository.findAll()).thenReturn(Flux.just(account));

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "simple-task", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.skipped()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.message()).isEqualTo("Account is disabled"));
        verifyNoInteractions(upstreamClient, openAiAccountTestClient, accountPoolService);
    }

    @Test
    void stripsOpenRouterOpenAiPrefixForOfficialOpenAiAccountTests() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = openAiAccount("openai-main", "sk-test");

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("gpt-5"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("openai-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "openai/gpt-5", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("gpt-5"));
        verify(openAiAccountTestClient).test(eq(account), eq("gpt-5"), eq("ping"));
    }

    @Test
    void exposesTestModelOptionsByAccountType() {
        AccountTestService service = new AccountTestService(
            objectMapper,
            mock(ProxyAccountRepository.class),
            mock(AccountPoolService.class),
            new KiroPayloadFactory(objectMapper, modelCatalog),
            mock(KiroUpstreamClient.class),
            mock(OpenAiAccountTestClient.class),
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestModelOptionsResponse options = service.modelOptions();

        assertThat(options.kiro()).extracting(AccountDtos.TestModelOption::value)
            .containsExactly("auto", "claude-sonnet-4.5", "simple-task", "claude-haiku-4.5", "claude-sonnet-4", "claude-opus-4.5");
        assertThat(options.openAi()).extracting(AccountDtos.TestModelOption::value)
            .hasSizeGreaterThan(78)
            .contains(
                "auto",
                "gpt-5.5",
                "gpt-5.4",
                "gpt-5.4-2026-03-05",
                "gpt-5.3-codex",
                "gpt-5.6",
                "gpt-6-astra",
                "o4-mini-2025-04-16"
            );
        assertThat(options.google()).extracting(AccountDtos.TestModelOption::value)
            .hasSizeGreaterThan(32)
            .contains("auto", "google/gemini-2.5-pro", "google/gemini-3-pro-preview", "google/gemini-3.5-flash", "google/gemini-3.7-flash")
            .doesNotContain("google/gemma-4-31b-it:free");
        assertThat(options.anthropic()).extracting(AccountDtos.TestModelOption::value)
            .hasSizeGreaterThanOrEqualTo(20)
            .contains(
                "auto",
                "claude-sonnet-4-5-20250929",
                "claude-opus-4-5-20251101",
                "claude-sonnet-4-6",
                "claude-haiku-4-5-20251001",
                "claude-opus-4-8",
                "claude-sonnet-5"
            );
        assertThat(options.anthropic()).extracting(AccountDtos.TestModelOption::value)
            .noneMatch(value -> value.startsWith("anthropic/"));
        assertThat(options.codex()).extracting(AccountDtos.TestModelOption::value)
            .containsExactly(
                "auto",
                "gpt-6",
                "gpt-6-astra",
                "gpt-6-mini",
                "gpt-5.5",
                "gpt-5.4",
                "gpt-5.4-nano",
                "gpt-5.4-pro",
                "gpt-5.3-chat-latest",
                "gpt-5.2",
                "gpt-5.2-chat-latest",
                "gpt-5.2-pro",
                "gpt-5.1",
                "gpt-5.1-chat-latest",
                "gpt-5",
                "gpt-5-mini",
                "gpt-5-nano",
                "gpt-5-pro",
                "gpt-4.1",
                "gpt-4.1-mini",
                "gpt-4o",
                "gpt-4o-mini"
            );
        assertThat(options.deepSeek()).extracting(AccountDtos.TestModelOption::value)
            .hasSizeGreaterThanOrEqualTo(13)
            .contains(
                "auto",
                "deepseek-chat",
                "deepseek-reasoner",
                "deepseek-v3.2",
                "deepseek-v4-flash",
                "deepseek-v4-pro"
            );
        assertThat(options.compatibleVendors()).isEmpty();
    }

    @Test
    void testsCustomCompatibleVendorWithCatalogModelIds() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        DefaultModelCatalogProvider catalog = mock(DefaultModelCatalogProvider.class);
        ProxyAccountEntity account = openAiAccount("or-main", "sk-or");
        account.setProvider("OpenRouter");
        account.setBaseUrl("https://openrouter.ai/api/v1");
        when(catalog.managedModels()).thenReturn(List.of(
            new tech.starryapi.model.ModelDtos.ManagedModelResponse(
                "or-kimi",
                "Kimi K2",
                "/assets/model-icons/or.png",
                "OpenRouter",
                "Custom",
                "moonshotai/kimi-k2",
                "OPENAI_CHAT_COMPLETIONS",
                "/v1/chat/completions",
                128000,
                null,
                true,
                false,
                "#4D6BFE",
                null
            )
        ));
        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("moonshotai/kimi-k2"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("or-main"), eq(0L), eq(true))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            mock(KiroUpstreamClient.class),
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class),
            catalog
        );

        AccountDtos.TestModelOptionsResponse options = service.modelOptions();
        assertThat(options.compatibleVendors()).singleElement().satisfies(vendor -> {
            assertThat(vendor.name()).isEqualTo("OpenRouter");
            assertThat(vendor.icon()).isEqualTo("/assets/model-icons/or.png");
            assertThat(vendor.color()).isEqualTo("#4D6BFE");
            assertThat(vendor.models()).extracting(AccountDtos.TestModelOption::value)
                .containsExactly("auto", "moonshotai/kimi-k2");
        });

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true))
            .block();
        assertThat(response).isNotNull();
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("moonshotai/kimi-k2"));
        verify(openAiAccountTestClient).test(eq(account), eq("moonshotai/kimi-k2"), eq("ping"));
    }

    @Test
    void testsCodexAccountsWithCodexDefaultModel() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = openAiAccount("codex-main", "codex-token");
        account.setAuthMethod(AccountPlatforms.OPENAI_CODEX_AUTH);

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("gpt-5.5"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("codex-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("gpt-5.5"));
        verify(openAiAccountTestClient).test(eq(account), eq("gpt-5.5"), eq("ping"));
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void normalizesLegacyCodexModelForChatGptAccountTests() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = openAiAccount("codex-main", "codex-token");
        account.setAuthMethod(AccountPlatforms.OPENAI_CODEX_AUTH);

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(openAiAccountTestClient.test(eq(account), eq("gpt-5.5"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("codex-main"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "gpt-5-codex", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> assertThat(item.model()).isEqualTo("gpt-5.5"));
        verify(openAiAccountTestClient).test(eq(account), eq("gpt-5.5"), eq("ping"));
        verifyNoInteractions(upstreamClient);
    }

    @Test
    void reportsRootUpstreamErrorWhenRetryWrapperIsPresent() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");
        UpstreamException root = new UpstreamException(429, "Kiro upstream error 429 on amazonq: quota", true);

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("auto")))
            .thenReturn(Mono.error(Exceptions.retryExhausted("Retries exhausted: 2/2", root)));
        when(accountPoolService.recordTestFailure(
            eq("kiro-main"),
            eq(AccountPoolService.UpstreamErrorType.RECOVERABLE),
            eq(429),
            eq("Kiro upstream error 429 on amazonq: quota"),
            eq(false)
        ))
            .thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, false))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.failed()).isEqualTo(1);
        assertThat(response.items()).singleElement()
            .satisfies(item -> {
                assertThat(item.statusCode()).isEqualTo(429);
                assertThat(item.detail()).isEqualTo("Kiro upstream error 429 on amazonq: quota");
            });
    }

    @Test
    void updatesAccountStatusByDefaultAfterFailedTest() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");
        UpstreamException root = new UpstreamException(503, "temporary unavailable", true);

        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("auto")))
            .thenReturn(Mono.error(root));
        when(accountPoolService.recordTestFailure(
            eq("kiro-main"),
            eq(AccountPoolService.UpstreamErrorType.RECOVERABLE),
            eq(503),
            eq("temporary unavailable"),
            eq(true)
        ))
            .thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog),
            upstreamClient,
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class)
        );

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, null))
            .block();

        assertThat(response).isNotNull();
        assertThat(response.failed()).isEqualTo(1);
        verify(accountPoolService).recordTestFailure(
            eq("kiro-main"),
            eq(AccountPoolService.UpstreamErrorType.RECOVERABLE),
            eq(503),
            eq("temporary unavailable"),
            eq(true)
        );
    }

    @Test
    void aBrokenOutboundRouteIsReportedButDoesNotCountAgainstTheAccount() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        KiroUpstreamClient upstreamClient = mock(KiroUpstreamClient.class);
        ProxyAccountEntity account = account("kiro-main", "token");
        when(repository.findAll()).thenReturn(Flux.just(account));
        when(upstreamClient.complete(any(ProxyAccountEntity.class), any(ObjectNode.class), eq("auto"))).thenReturn(Mono.error(
            tech.starryapi.egress.EgressException.notSent(tech.starryapi.egress.EgressFailure.PROXY_CONNECT_FAILED,
                new java.net.ConnectException("refused for user:secret@127.0.0.1"))));

        AccountTestService service = new AccountTestService(objectMapper, repository, accountPoolService,
            new KiroPayloadFactory(objectMapper, modelCatalog), upstreamClient, mock(OpenAiAccountTestClient.class),
            mock(AnthropicUpstreamClient.class));

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true)).block();

        assertThat(response.failed()).isEqualTo(1);
        assertThat(response.items()).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo("FAILED");
            assertThat(item.detail()).isEqualTo(tech.starryapi.egress.EgressFailure.PROXY_CONNECT_FAILED.message());
        });
        verifyNoInteractions(accountPoolService);
    }

    // ---- a relay for another vendor's models is tested with the name it serves them under (design 7.4) ----

    private ProxyAccountEntity relayAccount() {
        ProxyAccountEntity account = openAiAccount("relay-1", "sk-relay");
        account.setProvider(AccountPlatforms.OPENAI_COMPATIBLE_PROVIDER);
        account.setBaseUrl("https://relay.example/v1");
        return account;
    }

    private static SourceTierSnapshot relayConfiguration(boolean exclusive) {
        return SourceTierSnapshot.of(3L,
            List.of(new SourceTierSnapshot.VendorConfig("anthropic", true, false, false, true, 16, true, 1L)),
            List.of(new SourceTierSnapshot.Tier("anthropic", "relay", 1, "Relay", java.math.BigDecimal.ONE, java.util.Set.of(), true, true, null)),
            List.of(new SourceTierSnapshot.Member("anthropic", "relay-1", "relay", "OPENAI_CHAT", exclusive, false, false, false, false, true,
                "NONE", 540, true, true)),
            List.of(new SourceTierSnapshot.MemberModel("anthropic", "relay-1", "claude-sonnet-4.5", "Relay/Claude-Sonnet-4.5", 200_000, 8192, true, null, null),
                new SourceTierSnapshot.MemberModel("anthropic", "relay-1", "claude-haiku-4.5", "Relay/Claude-Haiku-4.5", 200_000, 8192, true, null, null)),
            List.of());
    }

    private AccountTestService serviceFor(ProxyAccountEntity account, OpenAiAccountTestClient client, SourceTierRegistry registry) {
        return serviceFor(account, client, registry, mock(AccountPoolService.class));
    }

    private AccountTestService serviceFor(
        ProxyAccountEntity account,
        OpenAiAccountTestClient client,
        SourceTierRegistry registry,
        AccountPoolService accountPoolService
    ) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAll()).thenReturn(Flux.just(account));
        when(client.test(any(), any(), any())).thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(any(), eq(0L), eq(false))).thenReturn(Mono.empty());
        return new AccountTestService(objectMapper, repository, accountPoolService, new KiroPayloadFactory(objectMapper, modelCatalog),
            mock(KiroUpstreamClient.class), client, mock(AnthropicUpstreamClient.class), modelCatalog, registry);
    }

    private static SourceTierRegistry registryOf(SourceTierSnapshot snapshot) {
        SourceTierRegistry registry = mock(SourceTierRegistry.class);
        when(registry.loaded()).thenReturn(true);
        when(registry.snapshot()).thenReturn(snapshot);
        return registry;
    }

    private String testedWith(AccountTestService service, OpenAiAccountTestClient client, ProxyAccountEntity account, String model) {
        AccountDtos.TestAccountsResponse response = service.test(new AccountDtos.TestAccountsRequest(null, true, model, "ping", 1, false)).block();
        assertThat(response.success()).isEqualTo(1);
        ArgumentCaptor<String> tested = ArgumentCaptor.forClass(String.class);
        verify(client).test(eq(account), tested.capture(), eq("ping"));
        assertThat(response.items().getFirst().model()).isEqualTo(tested.getValue());
        return tested.getValue();
    }

    @Test
    void aRelayIsTestedWithTheWireNameOfItsFirstMappingNotWithTheDefaultModelOfACompatibleKey() {
        ProxyAccountEntity account = relayAccount();
        OpenAiAccountTestClient client = mock(OpenAiAccountTestClient.class);
        AccountTestService service = serviceFor(account, client, registryOf(relayConfiguration(true)));

        // The scheduled and automatic tests ask for auto (a Claude model is no better: the compatible key's default would replace it).
        assertThat(testedWith(service, client, account, "auto")).isEqualTo("Relay/Claude-Haiku-4.5");
    }

    @Test
    void aModelTheRelayMapsIsTestedUnderItsOwnWireName() {
        ProxyAccountEntity account = relayAccount();
        OpenAiAccountTestClient client = mock(OpenAiAccountTestClient.class);
        AccountTestService service = serviceFor(account, client, registryOf(relayConfiguration(true)));

        assertThat(testedWith(service, client, account, "claude-sonnet-4.5")).isEqualTo("Relay/Claude-Sonnet-4.5");
    }

    @Test
    void aRelayThatAlsoServesOtherModelsIsStillTestedWithTheModelAskedFor() {
        ProxyAccountEntity account = relayAccount();
        OpenAiAccountTestClient client = mock(OpenAiAccountTestClient.class);
        AccountTestService service = serviceFor(account, client, registryOf(relayConfiguration(false)));

        assertThat(testedWith(service, client, account, "glm-4.6")).isEqualTo("glm-4.6");
    }

    @Test
    void anAccountThatIsNoRelayOrATestBeforeTheTiersAreLoadedIsTestedAsBefore() {
        ProxyAccountEntity account = relayAccount();
        String before;
        OpenAiAccountTestClient plain = mock(OpenAiAccountTestClient.class);
        before = testedWith(serviceFor(account, plain, null), plain, account, "auto");

        // No registry at all.
        assertThat(before).isNotEqualTo("Relay/Claude-Haiku-4.5");
        // A registry that has not loaded.
        SourceTierRegistry unloaded = mock(SourceTierRegistry.class);
        when(unloaded.loaded()).thenReturn(false);
        OpenAiAccountTestClient waiting = mock(OpenAiAccountTestClient.class);
        assertThat(testedWith(serviceFor(account, waiting, unloaded), waiting, account, "auto")).isEqualTo(before);
        verify(unloaded, org.mockito.Mockito.never()).snapshot();
        // A registry in which this account is nobody's relay.
        OpenAiAccountTestClient other = mock(OpenAiAccountTestClient.class);
        ProxyAccountEntity stranger = relayAccount();
        stranger.setAccountId("another-account");
        assertThat(testedWith(serviceFor(stranger, other, registryOf(relayConfiguration(true))), other, stranger, "auto")).isEqualTo(before);
        // A registry with nothing configured.
        OpenAiAccountTestClient nothing = mock(OpenAiAccountTestClient.class);
        assertThat(testedWith(serviceFor(account, nothing, registryOf(SourceTierSnapshot.EMPTY)), nothing, account, "auto")).isEqualTo(before);
    }

    /** The raw answer of a relay, as the OpenAI test client puts it into its error: the words the health test reads. */
    private static final String REVOKED_BY_THE_RELAY =
        "OpenAI account test error 401: {\"error\":{\"code\":\"token_invalidated\",\"message\":\"account disabled\"}}";

    private AccountDtos.TestAccountsResponse testFailing(AccountTestService service) {
        return service.test(new AccountDtos.TestAccountsRequest(null, true, "auto", "ping", 1, true)).block();
    }

    @Test
    void whatARelayCallsItsOwnKeyDoesNotDisableTheAccountTheTestFailedOnButIsRecordedAsAnyOtherFailureIs() {
        ProxyAccountEntity account = relayAccount();
        OpenAiAccountTestClient client = mock(OpenAiAccountTestClient.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        AccountTestService service = serviceFor(account, client, registryOf(relayConfiguration(true)), accountPoolService);
        when(client.test(any(), any(), any())).thenReturn(Mono.error(new UpstreamException(401, REVOKED_BY_THE_RELAY, false)));
        when(accountPoolService.recordTestFailure(eq("relay-1"), any(), eq(401), anyString(), eq(true), eq(false), eq(false)))
            .thenReturn(Mono.empty());

        AccountDtos.TestAccountsResponse response = testFailing(service);

        assertThat(response.failed()).isEqualTo(1);
        // The status is recorded all the same; only the relay's words are kept from counting as proof that the key is gone for good.
        verify(accountPoolService).recordTestFailure(
            eq("relay-1"), eq(AccountPoolService.UpstreamErrorType.FATAL), eq(401), eq(REVOKED_BY_THE_RELAY), eq(true), eq(false), eq(false));
        verify(accountPoolService, org.mockito.Mockito.never()).recordTestFailure(anyString(), any(), any(), anyString(), anyBoolean());
    }

    @Test
    void theSameWordsOfAnAccountThatIsNoRelayAreRecordedAsTheyAlwaysWere() {
        ProxyAccountEntity account = relayAccount();
        account.setAccountId("another-account");
        OpenAiAccountTestClient client = mock(OpenAiAccountTestClient.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        AccountTestService service = serviceFor(account, client, registryOf(relayConfiguration(true)), accountPoolService);
        when(client.test(any(), any(), any())).thenReturn(Mono.error(new UpstreamException(401, REVOKED_BY_THE_RELAY, false)));
        when(accountPoolService.recordTestFailure(eq("another-account"), any(), eq(401), anyString(), eq(true))).thenReturn(Mono.empty());

        testFailing(service);

        verify(accountPoolService).recordTestFailure(
            eq("another-account"), eq(AccountPoolService.UpstreamErrorType.FATAL), eq(401), eq(REVOKED_BY_THE_RELAY), eq(true));
        verify(accountPoolService, org.mockito.Mockito.never()).recordTestFailure(
            anyString(), any(), any(), anyString(), anyBoolean(), anyBoolean(), eq(false));
    }

    @Test
    void modelOptionsIncludeAdminAddedModelsForDefaultVendorsAndCanTestCustomDeepSeekModel() {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        AccountPoolService accountPoolService = mock(AccountPoolService.class);
        OpenAiAccountTestClient openAiAccountTestClient = mock(OpenAiAccountTestClient.class);
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
        catalog.applyCustomizations(List.of(
            new tech.starryapi.model.ModelCatalogCustomization(
                "gpt-custom-preview", "GPT Custom", null, "OpenAI", "GPT-5", "gpt-custom-preview",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 200_000, null, true, null
            ),
            new tech.starryapi.model.ModelCatalogCustomization(
                "claude-custom-preview", "Claude Custom", null, "Anthropic", "Claude 4", "claude-custom-preview",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 200_000, null, true, null
            ),
            new tech.starryapi.model.ModelCatalogCustomization(
                "gemini-custom-preview", "Gemini Custom", null, "Google", "Gemini 3", "gemini-custom-preview",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 200_000, null, true, null
            ),
            new tech.starryapi.model.ModelCatalogCustomization(
                "ds-custom-preview", "DS Custom", null, "DeepSeek", "DeepSeek V4", "ds-custom-preview",
                "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 200_000, null, true, null
            )
        ));
        ProxyAccountEntity deepSeek = deepSeekAccount("ds-1", "sk-ds");
        when(repository.findAll()).thenReturn(Flux.just(deepSeek));
        when(openAiAccountTestClient.test(eq(deepSeek), eq("ds-custom-preview"), eq("ping")))
            .thenReturn(Mono.just(new PlatformCompletionResult("OK", PlatformUsage.zero())));
        when(accountPoolService.recordTestSuccess(eq("ds-1"), eq(0L), eq(false))).thenReturn(Mono.empty());

        AccountTestService service = new AccountTestService(
            objectMapper,
            repository,
            accountPoolService,
            new KiroPayloadFactory(objectMapper, catalog),
            mock(KiroUpstreamClient.class),
            openAiAccountTestClient,
            mock(AnthropicUpstreamClient.class),
            catalog
        );

        AccountDtos.TestModelOptionsResponse options = service.modelOptions();
        assertThat(options.openAi()).extracting(AccountDtos.TestModelOption::value).contains("gpt-custom-preview");
        assertThat(options.anthropic()).extracting(AccountDtos.TestModelOption::value).contains("claude-custom-preview");
        assertThat(options.google()).extracting(AccountDtos.TestModelOption::value).contains("gemini-custom-preview");
        assertThat(options.deepSeek()).extracting(AccountDtos.TestModelOption::value).contains("ds-custom-preview");

        AccountDtos.TestAccountsResponse response = service
            .test(new AccountDtos.TestAccountsRequest(null, true, "ds-custom-preview", "ping", 1, false))
            .block();
        assertThat(response).isNotNull();
        assertThat(response.success()).isEqualTo(1);
        verify(openAiAccountTestClient).test(eq(deepSeek), eq("ds-custom-preview"), eq("ping"));
    }

    private ProxyAccountEntity account(String accountId, String accessToken) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setEmail(accountId + "@example.com");
        account.setAccessToken(accessToken);
        account.setEnabled(true);
        account.setQuotaUsed(0L);
        account.setQuotaLimit(1000L);
        account.setRegion("us-east-1");
        account.setAuthMethod("idc");
        return account;
    }

    private ProxyAccountEntity openAiAccount(String accountId, String accessToken) {
        ProxyAccountEntity account = account(accountId, accessToken);
        account.setRegion(null);
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setProvider(AccountPlatforms.OPENAI_PROVIDER);
        account.setBaseUrl(AccountPlatforms.DEFAULT_OPENAI_BASE_URL);
        return account;
    }

    private ProxyAccountEntity anthropicAccount(String accountId, String accessToken) {
        ProxyAccountEntity account = account(accountId, accessToken);
        account.setRegion(null);
        account.setAuthMethod(AccountPlatforms.OPENAI_API_KEY_AUTH);
        account.setProvider(AccountPlatforms.ANTHROPIC_PROVIDER);
        account.setBaseUrl(AccountPlatforms.DEFAULT_ANTHROPIC_BASE_URL);
        return account;
    }

    private ProxyAccountEntity deepSeekAccount(String accountId, String accessToken) {
        ProxyAccountEntity account = openAiAccount(accountId, accessToken);
        account.setProvider(AccountPlatforms.DEEPSEEK_PROVIDER);
        account.setBaseUrl(AccountPlatforms.DEFAULT_DEEPSEEK_BASE_URL);
        return account;
    }
}
