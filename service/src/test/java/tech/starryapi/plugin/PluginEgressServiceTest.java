package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.config.ProductionWebClients;
import tech.starryapi.egress.AccountEgressTransport;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The HTTP client of plugins: whose route a request takes (the account's, a channel's, or none), what is refused before
 * anything is sent, what is sent, and what comes back as events. The route itself is the account egress filter's, which has
 * its own tests; here the client is a stand-in that records what it was asked to send.
 */
@Timeout(60)
class PluginEgressServiceTest {

    private final ProxyAccountRepository accounts = mock(ProxyAccountRepository.class);
    private final List<ClientRequest> sent = new CopyOnWriteArrayList<>();

    private static ProxyAccountEntity account(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider("WorkBuddy");
        account.setBaseUrl("plugin://workbuddy/" + accountId + "/v1");
        return account;
    }

    /** A client that records the request and answers it with {@code response}. */
    private PluginEgressService serviceAnswering(ClientResponse response) {
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            sent.add(request);
            return Mono.just(response);
        }).build();
        return new PluginEgressService(client, accounts);
    }

    private static ClientResponse response(int status, Flux<DataBuffer> body, String... headers) {
        ClientResponse.Builder builder = ClientResponse.create(org.springframework.http.HttpStatusCode.valueOf(status),
            ProductionWebClients.strategies());
        for (int index = 0; index < headers.length; index += 2) {
            builder.header(headers[index], headers[index + 1]);
        }
        return builder.body(body).build();
    }

    private static DataBuffer buffer(String text) {
        return DefaultDataBufferFactory.sharedInstance.wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    private static PluginEgressRequest get(String accountId, UUID channel, String url) {
        return new PluginEgressRequest(accountId, channel, "GET", URI.create(url), Map.of(), null);
    }

    // ---- whose route ----

    @Test
    void aRequestForAnAccountTakesTheRouteOfThatAccountAndNoOther() {
        ProxyAccountEntity account = account("wb-1");
        when(accounts.findByAccountId("wb-1")).thenReturn(Mono.just(account));
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        service.exchange(get("wb-1", UUID.randomUUID(), "https://api.example.com/v1/x")).blockLast(Duration.ofSeconds(30));

        assertThat(sent).singleElement().satisfies(request -> {
            assertThat(request.attributes().get(AccountEgressTransport.ACCOUNT)).as("the account wins over the channel").isSameAs(account);
            assertThat(request.attributes()).doesNotContainKey(AccountEgressTransport.CHANNEL);
            assertThat(request.url()).isEqualTo(URI.create("https://api.example.com/v1/x"));
        });
    }

    @Test
    void aRequestWithoutAnAccountTakesTheChannelItNames() {
        UUID channel = UUID.randomUUID();
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        service.exchange(get(null, channel, "https://api.example.com/v1/x")).blockLast(Duration.ofSeconds(30));

        assertThat(sent).singleElement().satisfies(request -> {
            assertThat(request.attributes().get(AccountEgressTransport.CHANNEL)).isEqualTo(channel);
            assertThat(request.attributes()).doesNotContainKey(AccountEgressTransport.ACCOUNT);
        });
    }

    @Test
    void aRequestThatNamesNeitherGoesDirectly() {
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        service.exchange(get(null, null, "http://example.com/")).blockLast(Duration.ofSeconds(30));

        assertThat(sent).singleElement().satisfies(request -> {
            assertThat(request.attributes()).doesNotContainKey(AccountEgressTransport.ACCOUNT);
            assertThat(request.attributes()).doesNotContainKey(AccountEgressTransport.CHANNEL);
        });
    }

    @Test
    void anAccountThatDoesNotExistIsRefusedAndNothingIsSent() {
        when(accounts.findByAccountId("ghost")).thenReturn(Mono.empty());
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        assertThatThrownBy(() -> service.exchange(get("ghost", null, "https://api.example.com/")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(sent).isEmpty();
    }

    // ---- what is refused ----

    @Test
    void onlyHttpAndHttpsUrlsAreSentAndEverythingElseIsRefusedBeforeAnythingIsLookedUp() {
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        for (String url : List.of("plugin://workbuddy/wb-1/v1/chat/completions", "PLUGIN://workbuddy/wb-1/v1", "ftp://example.com/x",
            "file:///etc/passwd", "jar:file:/x.jar!/y", "ws://example.com/socket", "mailto:someone@example.com", "/relative/path",
            "https:///no-host")) {
            assertThatThrownBy(() -> service.exchange(get("wb-1", null, url)).blockLast(Duration.ofSeconds(30)))
                .as(url).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void httpAndHttpsAreAcceptedInAnyCase() {
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        service.exchange(get(null, null, "HTTPS://example.com/x")).blockLast(Duration.ofSeconds(30));
        service.exchange(get(null, null, "Http://example.com/y")).blockLast(Duration.ofSeconds(30));

        assertThat(sent).hasSize(2);
    }

    // ---- what is sent ----

    @Test
    void theMethodTheBodyAndTheHeadersAreSentExceptTheOnesTheHostFrames() {
        PluginEgressService service = serviceAnswering(response(204, Flux.empty()));
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        headers.put("Authorization", List.of("Bearer upstream-token"));
        headers.put("Accept", List.of("application/json", "text/event-stream"));
        headers.put("Content-Type", List.of("application/json"));
        headers.put("Host", List.of("evil.example.com"));
        headers.put("Content-Length", List.of("999"));
        headers.put("Transfer-Encoding", List.of("chunked"));
        headers.put("Connection", List.of("upgrade"));
        headers.put("X-Trace", List.of("t-1"));

        service.exchange(new PluginEgressRequest(null, null, "post", URI.create("https://api.example.com/v1/chat"), headers,
            "{\"model\":\"m\"}".getBytes(StandardCharsets.UTF_8))).blockLast(Duration.ofSeconds(30));

        ClientRequest sentRequest = sent.getFirst();
        assertThat(sentRequest.method().name()).isEqualTo("POST");
        assertThat(sentRequest.headers().get("Authorization")).containsExactly("Bearer upstream-token");
        assertThat(sentRequest.headers().get("Accept")).containsExactly("application/json", "text/event-stream");
        assertThat(sentRequest.headers().getFirst("X-Trace")).isEqualTo("t-1");
        assertThat(sentRequest.headers().headerNames()).as("framing headers are the host's")
            .noneMatch(name -> List.of("host", "content-length", "transfer-encoding", "connection").contains(name.toLowerCase()));
        // What the codecs write for the body, read from a stand-in for the request on the wire.
        org.springframework.mock.http.client.reactive.MockClientHttpRequest wire =
            new org.springframework.mock.http.client.reactive.MockClientHttpRequest(sentRequest.method(), sentRequest.url());
        sentRequest.writeTo(wire, ProductionWebClients.strategies()).block(Duration.ofSeconds(30));
        assertThat(wire.getBodyAsString().block(Duration.ofSeconds(30))).isEqualTo("{\"model\":\"m\"}");
    }

    @Test
    void aRequestWithoutABodyIsSentWithoutOne() {
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        service.exchange(get(null, null, "https://api.example.com/v1/models")).blockLast(Duration.ofSeconds(30));

        ClientRequest sentRequest = sent.getFirst();
        org.springframework.mock.http.client.reactive.MockClientHttpRequest wire =
            new org.springframework.mock.http.client.reactive.MockClientHttpRequest(sentRequest.method(), sentRequest.url());
        sentRequest.writeTo(wire, ProductionWebClients.strategies()).block(Duration.ofSeconds(30));
        assertThat(wire.getBodyAsString().defaultIfEmpty("").block(Duration.ofSeconds(30))).isEmpty();
    }

    // ---- what comes back ----

    @Test
    void theHeadComesFirstThenTheBodyChunksInTheOrderTheyArrive() {
        PluginEgressService service = serviceAnswering(response(
            201, Flux.just(buffer("one"), buffer("two"), buffer("three")), "Content-Type", "text/plain", "X-Id", "7"));

        List<PluginWireEvent> events = service.exchange(get(null, null, "https://api.example.com/")).collectList().block(Duration.ofSeconds(30));

        assertThat(events).hasSize(4);
        PluginWireEvent.Head head = (PluginWireEvent.Head) events.getFirst();
        assertThat(head.status()).isEqualTo(201);
        assertThat(head.headers().get("X-Id")).containsExactly("7");
        assertThat(head.headers().get("Content-Type")).containsExactly("text/plain");
        assertThat(events.subList(1, 4)).containsExactly(
            new PluginWireEvent.Data("one".getBytes(StandardCharsets.UTF_8)),
            new PluginWireEvent.Data("two".getBytes(StandardCharsets.UTF_8)),
            new PluginWireEvent.Data("three".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void anErrorStatusIsAnAnswerAndNotAFailure() {
        PluginEgressService service = serviceAnswering(response(
            HttpStatus.TOO_MANY_REQUESTS.value(), Flux.just(buffer("{\"error\":1}")), "Retry-After", "3"));

        List<PluginWireEvent> events = service.exchange(get(null, null, "https://api.example.com/")).collectList().block(Duration.ofSeconds(30));

        PluginWireEvent.Head head = (PluginWireEvent.Head) events.getFirst();
        assertThat(head.status()).isEqualTo(429);
        assertThat(head.headers().get("Retry-After")).containsExactly("3");
        assertThat(events).hasSize(2);
    }

    @Test
    void theBodyIsPassedOnAsItArrivesAndNotHeldUntilItIsDone() {
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        PluginEgressService service = serviceAnswering(response(200, body.asFlux()));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")))
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head head && head.status() == 200)
            .then(() -> body.tryEmitNext(buffer("first")))
            .expectNext(new PluginWireEvent.Data("first".getBytes(StandardCharsets.UTF_8)))
            .then(() -> body.tryEmitNext(buffer("second")))
            .expectNext(new PluginWireEvent.Data("second".getBytes(StandardCharsets.UTF_8)))
            .then(body::tryEmitComplete)
            .verifyComplete();
    }

    @Test
    void stoppingTheReadingCancelsTheBodyAndSoReleasesTheConnection() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        PluginEgressService service = serviceAnswering(response(200, body.asFlux().doOnCancel(() -> cancelled.set(true))));
        body.tryEmitNext(buffer("some of the body"));

        // The Head and the first chunk: the body is being read when the reader goes away.
        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")))
            .expectNextCount(2)
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertThat(cancelled.get()).isTrue();
    }

    @Test
    void aFailureOfTheRouteBeforeAnythingWasSentIsTheStreamsFailureAndSaysSoInTheTypeAPluginKnows() {
        EgressException route = EgressException.notSent(EgressFailure.PROXY_CONNECT_FAILED, new IllegalStateException("10.0.0.1"));
        WebClient client = WebClient.builder().exchangeFunction(request -> Mono.error(route)).build();
        PluginEgressService service = new PluginEgressService(client, accounts);

        assertThatThrownBy(() -> service.exchange(get(null, UUID.randomUUID(), "https://api.example.com/")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                assertThat(error.requestMayHaveBeenSent()).as("the route knows it did not write the request").isFalse();
                assertThat(error.getMessage()).isEqualTo(PluginEgressService.NOT_SENT).doesNotContain("10.0.0.1", "proxy", "api.example.com");
                assertThat(error.getCause()).as("what the route said, for diagnostics").isSameAs(route);
            });
    }

    @Test
    void aFailureOfTheRouteAfterTheRequestMayHaveBeenWrittenSaysThatToo() {
        EgressException route = EgressException.maybeSent(EgressFailure.PROXY_TRANSPORT_FAILED, new java.net.ConnectException("late"));
        WebClient client = WebClient.builder().exchangeFunction(request -> Mono.error(route)).build();
        PluginEgressService service = new PluginEgressService(client, accounts);

        assertThatThrownBy(() -> service.exchange(get(null, UUID.randomUUID(), "https://api.example.com/")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                assertThat(error.requestMayHaveBeenSent()).as("the route's word, whatever its transport reported underneath").isTrue();
                assertThat(error.getMessage()).isEqualTo(PluginEgressService.MAY_BE_SENT);
                assertThat(error.getCause()).isSameAs(route);
            });
    }

    // ---- over a real connection ----

    @Test
    void overARealConnectionTheRequestArrivesAndTheAnswerComesBackWithItsBytes() throws Exception {
        AtomicReference<String> seenBody = new AtomicReference<>();
        AtomicReference<String> seenMethod = new AtomicReference<>();
        AtomicReference<String> seenAuth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            seenMethod.set(exchange.getRequestMethod());
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] answer = "{\"echo\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-Echo", "yes");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        try {
            PluginEgressService service = new PluginEgressService(ProductionWebClients.builder().build(), accounts);

            List<PluginWireEvent> events = new ArrayList<>(service.exchange(new PluginEgressRequest(null, null, "POST",
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/echo"),
                Map.of("Authorization", List.of("Bearer remote-token"), "Content-Type", List.of("application/json")),
                "{\"ask\":1}".getBytes(StandardCharsets.UTF_8))).collectList().block(Duration.ofSeconds(30)));

            assertThat(seenMethod.get()).isEqualTo("POST");
            assertThat(seenAuth.get()).isEqualTo("Bearer remote-token");
            assertThat(seenBody.get()).isEqualTo("{\"ask\":1}");
            PluginWireEvent.Head head = (PluginWireEvent.Head) events.getFirst();
            assertThat(head.status()).isEqualTo(200);
            assertThat(head.headers().entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase("x-echo")).findFirst()
                .orElseThrow().getValue()).containsExactly("yes");
            StringBuilder text = new StringBuilder();
            events.stream().skip(1).forEach(event -> text.append(new String(((PluginWireEvent.Data) event).bytes(), StandardCharsets.UTF_8)));
            assertThat(text).hasToString("{\"echo\":true}");
        } finally {
            server.stop(0);
        }
    }

    // ---- whether a failure before the Head may have left the request behind ----

    /** A failure the pool and the TLS layer name by class, which the host's own classifier reads by simple name too. */
    private static final class PoolAcquirePendingLimitException extends RuntimeException {
    }

    private static final class SslHandshakeTimeoutException extends RuntimeException {
    }

    private static Stream<Arguments> failuresAndWhetherTheRequestMayHaveBeenSent() {
        return Stream.of(
            Arguments.of(new java.net.ConnectException("Connection refused: /10.1.2.3:443"), false),
            Arguments.of(new java.net.UnknownHostException("api.secret-vendor.example"), false),
            Arguments.of(new java.net.NoRouteToHostException("no route"), false),
            Arguments.of(new io.netty.channel.ConnectTimeoutException("connection timed out: /10.1.2.3:443"), false),
            Arguments.of(new PoolAcquirePendingLimitException(), false),
            Arguments.of(new javax.net.ssl.SSLHandshakeException("handshake failed"), false),
            Arguments.of(new SslHandshakeTimeoutException(), false),
            Arguments.of(new io.netty.handler.proxy.ProxyConnectException("proxy refused"), false),
            Arguments.of(new RuntimeException("wrapped", new java.net.ConnectException("refused")), false),
            Arguments.of(new java.net.SocketTimeoutException("Read timed out"), true),
            Arguments.of(io.netty.handler.timeout.ReadTimeoutException.INSTANCE, true),
            Arguments.of(new java.io.IOException("Connection reset by peer"), true),
            Arguments.of(new java.io.EOFException("closed before the response"), true),
            Arguments.of(new IllegalStateException("something this host has never seen"), true),
            Arguments.of(new RuntimeException("wrapped", new java.net.SocketTimeoutException("Read timed out")), true),
            // The route knows whether it wrote the request: what its transport reported underneath does not matter.
            Arguments.of(EgressException.notSent(EgressFailure.PROXY_CONNECT_FAILED, new java.net.SocketTimeoutException("late")), false),
            Arguments.of(EgressException.maybeSent(EgressFailure.PROXY_TRANSPORT_FAILED, new java.net.ConnectException("late")), true));
    }

    @ParameterizedTest
    @MethodSource("failuresAndWhetherTheRequestMayHaveBeenSent")
    void everyFailureBeforeTheHeadIsAPluginEgressExceptionWithAFixedMessageAndAFlagThatDependsOnTheFailureOnly(Throwable failure, boolean mayHaveBeenSent) {
        WebClient client = WebClient.builder().exchangeFunction(request -> Mono.error(
            new org.springframework.web.reactive.function.client.WebClientRequestException(failure, org.springframework.http.HttpMethod.GET,
                request.url(), request.headers()))).build();
        PluginEgressService service = new PluginEgressService(client, accounts);

        assertThatThrownBy(() -> service.exchange(get(null, null, "https://api.secret-vendor.example/v1/x?key=SECRET")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                assertThat(error.requestMayHaveBeenSent()).isEqualTo(mayHaveBeenSent);
                assertThat(error.getMessage()).isEqualTo(mayHaveBeenSent ? PluginEgressService.MAY_BE_SENT : PluginEgressService.NOT_SENT)
                    .doesNotContain("secret-vendor", "SECRET", "10.1.2.3", "/v1/x");
                assertThat(PluginEgressException.find(error.getCause())).isNull();
                assertThat(error.getCause()).as("the failure itself is kept, for diagnostics").isNotNull();
            });
        assertThat(PluginEgressService.neverSent(failure)).isEqualTo(!mayHaveBeenSent);
    }

    @Test
    void theRuleIsSafeOnACauseChainThatLoopsOrIsVeryDeep() {
        RuntimeException looping = new RuntimeException("loops") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        Throwable deep = new java.net.ConnectException("refused");
        for (int level = 0; level < 100; level++) {
            deep = new RuntimeException("level " + level, deep);
        }

        assertThat(PluginEgressService.neverSent(looping)).isFalse();
        assertThat(PluginEgressService.neverSent(deep)).as("the connect failure is deeper than the rule looks").isFalse();
        assertThat(PluginEgressService.neverSent(null)).isFalse();
    }

    @Test
    void anAccountThatCouldNotBeLookedUpFailsTheRequestAsNotSentAndNothingIsSent() {
        when(accounts.findByAccountId("wb-1")).thenReturn(Mono.error(new IllegalStateException("database down at db.internal")));
        PluginEgressService service = serviceAnswering(response(200, Flux.empty()));

        assertThatThrownBy(() -> service.exchange(get("wb-1", null, "https://api.example.com/")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                assertThat(error.requestMayHaveBeenSent()).isFalse();
                assertThat(error.getMessage()).isEqualTo(PluginEgressService.NOT_SENT).doesNotContain("db.internal");
            });
        assertThat(sent).isEmpty();
    }

    @Test
    void whatFailsAfterTheHeadIsTheTransportsOwnFailureAndNotAPluginEgressException() {
        IllegalStateException cut = new IllegalStateException("the answer broke off");
        PluginEgressService service = serviceAnswering(response(200, Flux.concat(Flux.just(buffer("part")), Flux.error(cut))));

        List<PluginWireEvent> seen = new ArrayList<>();
        assertThatThrownBy(() -> service.exchange(get(null, null, "https://api.example.com/")).doOnNext(seen::add).blockLast(Duration.ofSeconds(30)))
            .isSameAs(cut);
        assertThat(seen).hasSize(2);
        assertThat(seen.getFirst()).isInstanceOf(PluginWireEvent.Head.class);
    }

    // ---- the failures of a real connection ----

    private static PluginEgressService serviceOverARealClient(ProxyAccountRepository accounts, Duration responseTimeout) {
        reactor.netty.http.client.HttpClient httpClient = reactor.netty.http.client.HttpClient.create();
        if (responseTimeout != null) {
            httpClient = httpClient.responseTimeout(responseTimeout);
        }
        WebClient client = ProductionWebClients.builder()
            .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(httpClient)).build();
        return new PluginEgressService(client, accounts);
    }

    @Test
    void aRefusedConnectionIsAFailureThatSaysTheRequestWasNotSent() throws Exception {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }

        assertThatThrownBy(() -> serviceOverARealClient(accounts, null)
            .exchange(get(null, null, "http://127.0.0.1:" + closedPort + "/v1/x")).blockLast(Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                assertThat(error.requestMayHaveBeenSent()).isFalse();
                assertThat(error.getMessage()).doesNotContain("127.0.0.1", String.valueOf(closedPort));
            });
    }

    @Test
    void anUnresolvableHostIsAFailureThatSaysTheRequestWasNotSent() {
        assertThatThrownBy(() -> serviceOverARealClient(accounts, null)
            .exchange(get(null, null, "http://no-such-host.invalid/v1/x")).blockLast(Duration.ofSeconds(50)))
            .isInstanceOfSatisfying(PluginEgressException.class, error -> assertThat(error.requestMayHaveBeenSent()).isFalse());
    }

    @Test
    void aServerThatAnswersNothingInTimeIsAFailureThatSaysTheRequestMayHaveBeenSent() throws Exception {
        try (RawServer server = new RawServer(RawServer.Behaviour.SILENT)) {
            assertThatThrownBy(() -> serviceOverARealClient(accounts, Duration.ofMillis(400))
                .exchange(get(null, null, server.url("/v1/x"))).blockLast(Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(PluginEgressException.class, error -> {
                    assertThat(error.requestMayHaveBeenSent()).as("the request was written; the server may be working on it").isTrue();
                    assertThat(error.getMessage()).isEqualTo(PluginEgressService.MAY_BE_SENT);
                });
            assertThat(server.heads).as("the request did reach the server").hasSize(1);
        }
    }

    @Test
    void aConnectionThatIsResetAfterTheRequestWasWrittenIsAFailureThatSaysTheRequestMayHaveBeenSent() throws Exception {
        try (RawServer server = new RawServer(RawServer.Behaviour.RESET)) {
            assertThatThrownBy(() -> serviceOverARealClient(accounts, null)
                .exchange(new PluginEgressRequest(null, null, "POST", URI.create(server.url("/v1/x")), Map.of(),
                    "{\"prompt\":\"hello\"}".getBytes(StandardCharsets.UTF_8))).blockLast(Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(PluginEgressException.class, error -> assertThat(error.requestMayHaveBeenSent()).isTrue());
            assertThat(server.heads).hasSize(1);
        }
    }

    // ---- a reader that stops at the Head ----

    @Test
    void aReaderThatStopsAtTheHeadCancelsTheBodyAndSoReleasesTheConnectionToo() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        PluginEgressService service = serviceAnswering(response(200, body.asFlux().doOnCancel(() -> cancelled.set(true))));

        // Only the Head is read: the body was never asked for, and still goes away with the reader.
        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")))
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head)
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertThat(cancelled.get()).isTrue();
    }

    @Test
    void theBodyIsAskedForOnlyWhatTheReaderAsksForAfterTheHead() {
        List<Long> demand = new CopyOnWriteArrayList<>();
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        PluginEgressService service = serviceAnswering(response(200, body.asFlux().doOnRequest(demand::add)));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")), 0)
            .expectSubscription()
            .thenRequest(1)
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head)
            .then(() -> assertThat(demand).as("the Head was all that was asked for").isEmpty())
            .thenRequest(2)
            .then(() -> {
                assertThat(demand).as("the body is asked for what is left of the demand").containsExactly(2L);
                body.tryEmitNext(buffer("one"));
                body.tryEmitNext(buffer("two"));
                body.tryEmitNext(buffer("three"));
            })
            .expectNext(new PluginWireEvent.Data("one".getBytes(StandardCharsets.UTF_8)), new PluginWireEvent.Data("two".getBytes(StandardCharsets.UTF_8)))
            .thenRequest(1)
            .expectNext(new PluginWireEvent.Data("three".getBytes(StandardCharsets.UTF_8)))
            .then(body::tryEmitComplete)
            .verifyComplete();
    }

    /** A body that hands over its subscription only when {@code release} is counted down, on a thread of its own, as a network body may. */
    private static Flux<DataBuffer> bodyThatSubscribesLate(Flux<DataBuffer> body, java.util.concurrent.CountDownLatch release) {
        return new Flux<DataBuffer>() {
            @Override
            public void subscribe(reactor.core.CoreSubscriber<? super DataBuffer> actual) {
                Thread thread = new Thread(() -> {
                    try {
                        release.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    body.subscribe(actual);
                }, "late-body");
                thread.setDaemon(true);
                thread.start();
            }
        };
    }

    @Test
    void whatTheReaderAskedForBeforeTheBodyHadSubscribedIsAskedOfItOnceItHas() {
        List<Long> demand = new CopyOnWriteArrayList<>();
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        PluginEgressService service = serviceAnswering(response(200, bodyThatSubscribesLate(body.asFlux().doOnRequest(demand::add), release)));
        body.tryEmitNext(buffer("one"));
        body.tryEmitNext(buffer("two"));
        body.tryEmitNext(buffer("three"));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")), 0)
            .expectSubscription()
            .thenRequest(1)
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head)
            .thenRequest(2)
            .then(() -> assertThat(demand).as("the body has not subscribed: nothing can be asked of it yet").isEmpty())
            .then(release::countDown)
            .expectNext(new PluginWireEvent.Data("one".getBytes(StandardCharsets.UTF_8)), new PluginWireEvent.Data("two".getBytes(StandardCharsets.UTF_8)))
            .then(() -> assertThat(demand).as("asked once, for what the reader had asked").containsExactly(2L))
            .thenRequest(1)
            .expectNext(new PluginWireEvent.Data("three".getBytes(StandardCharsets.UTF_8)))
            .then(body::tryEmitComplete)
            .expectComplete()
            .verify(Duration.ofSeconds(10));
    }

    @Test
    void aReaderThatAskedBeforeTheBodySubscribedAndWentAwayCancelsTheBodyWhenItArrivesToo() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        PluginEgressService service = serviceAnswering(
            response(200, bodyThatSubscribesLate(body.asFlux().doOnCancel(() -> cancelled.set(true)), release)));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")), 0)
            .expectSubscription()
            .thenRequest(3)
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head)
            .thenCancel()
            .verify(Duration.ofSeconds(30));
        release.countDown();

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!cancelled.get() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(cancelled.get()).as("the body that subscribed after the reader had gone is cancelled, so its connection is released").isTrue();
    }

    @Test
    void anAnswerWithoutABodyIsTheHeadAndThenTheEnd() {
        PluginEgressService service = serviceAnswering(response(204, Flux.empty()));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")), 0)
            .expectSubscription()
            .thenRequest(1)
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head head && head.status() == 204)
            .verifyComplete();
    }

    @Test
    void aBodyThatFailsBeforeTheReaderAskedForAnythingFailsTheStreamAfterTheHead() {
        IllegalStateException cut = new IllegalStateException("cut");
        PluginEgressService service = serviceAnswering(response(200, Flux.error(cut)));

        StepVerifier.create(service.exchange(get(null, null, "https://api.example.com/")), 0)
            .expectSubscription()
            .thenRequest(1)
            .expectNextMatches(event -> event instanceof PluginWireEvent.Head)
            .expectErrorMatches(error -> error == cut)
            .verify(Duration.ofSeconds(30));
    }

    @Test
    void overARealConnectionAReaderThatStopsAtTheHeadMakesTheServerSeeTheConnectionClose() throws Exception {
        try (RawServer server = new RawServer(RawServer.Behaviour.STREAMING)) {
            serviceOverARealClient(accounts, null).exchange(get(null, null, server.url("/stream"))).take(1).blockLast(Duration.ofSeconds(30));

            assertThat(server.awaitClosedByClient(1, Duration.ofSeconds(10)))
                .as("the connection of an answer whose body was never read is released, and the server is told").isTrue();
        }
    }

    /** A missing class in the plugin's own code, at the Head: Reactor lets it through, and nobody cancels anything. */
    @Test
    void overARealConnectionAReaderWhoseCodeBreaksAtTheHeadLeavesNoConnectionOpen() throws Exception {
        try (RawServer server = new RawServer(RawServer.Behaviour.STREAMING)) {
            serviceOverARealClient(accounts, null).exchange(get(null, null, server.url("/stream")))
                .doOnNext(event -> { throw new NoClassDefFoundError("reader"); }).subscribe(event -> { }, ignored -> { });

            assertThat(server.awaitClosedByClient(1, Duration.ofSeconds(10))).isTrue();
        }
    }

    @Test
    void overARealConnectionRepeatedReadsThatStopAtTheHeadDoNotUseUpASmallPool() throws Exception {
        try (RawServer server = new RawServer(RawServer.Behaviour.STREAMING)) {
            reactor.netty.resources.ConnectionProvider pool = reactor.netty.resources.ConnectionProvider.builder("egress-test")
                .maxConnections(2).pendingAcquireMaxCount(1).pendingAcquireTimeout(Duration.ofSeconds(3)).build();
            try {
                WebClient client = ProductionWebClients.builder().clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(
                    reactor.netty.http.client.HttpClient.create(pool))).build();
                PluginEgressService service = new PluginEgressService(client, accounts);

                for (int round = 0; round < 6; round++) {
                    List<PluginWireEvent> events = service.exchange(get(null, null, server.url("/stream"))).take(1).collectList().block(Duration.ofSeconds(10));
                    assertThat(events).as("round " + round + ": a connection was to be had").hasSize(1);
                }
                assertThat(server.awaitClosedByClient(6, Duration.ofSeconds(10))).isTrue();
            } finally {
                pool.dispose();
            }
        }
    }

    /**
     * A server written on a socket, for what the JDK's cannot do: answer in chunks for as long as the client listens, never
     * answer, or reset the connection; and say how many connections the client closed.
     */
    private static final class RawServer implements AutoCloseable {

        enum Behaviour { STREAMING, SILENT, RESET }

        private final java.net.ServerSocket server;
        private final Behaviour behaviour;
        final List<String> heads = new CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicInteger closedByClient = new java.util.concurrent.atomic.AtomicInteger();
        private volatile boolean stopped;

        RawServer(Behaviour behaviour) throws java.io.IOException {
            this.behaviour = behaviour;
            this.server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "raw-server-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getLocalPort() + path;
        }

        boolean awaitClosedByClient(int count, Duration timeout) throws InterruptedException {
            long end = System.nanoTime() + timeout.toNanos();
            while (closedByClient.get() < count && System.nanoTime() < end) {
                Thread.sleep(25);
            }
            return closedByClient.get() >= count;
        }

        private void acceptLoop() {
            while (!stopped) {
                try {
                    java.net.Socket socket = server.accept();
                    Thread handler = new Thread(() -> handle(socket), "raw-server-connection");
                    handler.setDaemon(true);
                    handler.start();
                } catch (java.io.IOException closed) {
                    return;
                }
            }
        }

        private void handle(java.net.Socket socket) {
            try (socket) {
                socket.setSoTimeout(100);
                java.io.InputStream in = socket.getInputStream();
                java.io.OutputStream out = socket.getOutputStream();
                StringBuilder head = new StringBuilder();
                int length = 0;
                while (!stopped) {
                    try {
                        int next = in.read();
                        if (next < 0) {
                            return;
                        }
                        head.append((char) next);
                        if (head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) {
                            break;
                        }
                    } catch (java.net.SocketTimeoutException again) {
                        // keep waiting for the rest of the head
                    }
                }
                for (String line : head.toString().split("\r\n")) {
                    if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                        length = Integer.parseInt(line.substring("content-length:".length()).trim());
                    }
                }
                in.readNBytes(length);
                heads.add(head.toString());
                switch (behaviour) {
                    case RESET -> {
                        socket.setSoLinger(true, 0);
                        return;
                    }
                    case SILENT -> waitForTheClient(in);
                    case STREAMING -> {
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        long lastChunk = System.nanoTime();
                        while (!stopped) {
                            try {
                                if (in.read() < 0) {
                                    closedByClient.incrementAndGet();
                                    return;
                                }
                            } catch (java.net.SocketTimeoutException idle) {
                                // nothing from the client: maybe it is time for another chunk
                            }
                            if (System.nanoTime() - lastChunk > 150_000_000L) {
                                out.write("5\r\nworld\r\n".getBytes(StandardCharsets.UTF_8));
                                out.flush();
                                lastChunk = System.nanoTime();
                            }
                        }
                    }
                }
            } catch (java.io.IOException closed) {
                if (behaviour == Behaviour.STREAMING) {
                    closedByClient.incrementAndGet();
                }
            }
        }

        private void waitForTheClient(java.io.InputStream in) throws java.io.IOException {
            long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!stopped && System.nanoTime() < end) {
                try {
                    if (in.read() < 0) {
                        return;
                    }
                } catch (java.net.SocketTimeoutException again) {
                    // keep waiting
                }
            }
        }

        @Override
        public void close() throws java.io.IOException {
            stopped = true;
            server.close();
        }
    }
}
