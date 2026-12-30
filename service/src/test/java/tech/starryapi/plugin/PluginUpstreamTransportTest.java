package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import tech.starryapi.config.ProductionWebClients;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code plugin://} requests of the shared client, answered by a plugin and not by the network: what the plugin is handed
 * (the bytes Spring's codecs wrote, the headers, the path split), what the caller reads back (status, headers, a body that
 * arrives as the plugin sends it), and what each way of failing says about whether the plugin had the request.
 */
@Timeout(60)
class PluginUpstreamTransportTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final List<PluginUpstreamRequest> received = new CopyOnWriteArrayList<>();
    private final PluginUpstreamTransport transport =
        new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofSeconds(30));
    private final WebClient client = ProductionWebClients.builder().filter(transport.filter()).build();

    // ---- fixtures ----

    private void serve(Function<PluginUpstreamRequest, Flux<PluginWireEvent>> behaviour) {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                received.add(request);
                return behaviour.apply(request);
            }
        });
    }

    private static PluginWireEvent head(int status, String... headers) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (int index = 0; index < headers.length; index += 2) {
            map.computeIfAbsent(headers[index], name -> new ArrayList<>()).add(headers[index + 1]);
        }
        return new PluginWireEvent.Head(status, map);
    }

    private static PluginWireEvent data(String text) {
        return new PluginWireEvent.Data(text.getBytes(StandardCharsets.UTF_8));
    }

    private static Flux<PluginWireEvent> json(int status, String body) {
        return Flux.just(head(status, "Content-Type", "application/json"), data(body));
    }

    private static Throwable failureOf(Mono<?> call) {
        return catchThrowable(call);
    }

    private static Throwable failureOf(Flux<?> call) {
        return catchThrowable(call.then());
    }

    private static Throwable catchThrowable(Mono<?> call) {
        try {
            call.block(Duration.ofSeconds(30));
            return null;
        } catch (Throwable thrown) {
            return thrown;
        }
    }

    private Mono<String> post(String url, Object body) {
        return client.post().uri(URI.create(url)).bodyValue(body)
            .exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty(""));
    }

    // ---- what the plugin is handed ----

    @Test
    void theJsonRequestArrivesAsTheBytesTheCodecsWroteWithHeadersQueryAndPathSplit() throws Exception {
        serve(request -> json(200, "{\"ok\":true}"));
        ObjectNode body = JSON.createObjectNode().put("model", "workbuddy-glm-5.2").put("stream", false);

        JsonNode answer = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions?a=b%20c&d=%E4%BD%A0"))
            .headers(headers -> headers.setBearerAuth("placeholder-token"))
            .bodyValue(body)
            .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(30));

        assertThat(answer.path("ok").asBoolean(false)).isTrue();
        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.accountId()).isEqualTo("wb-1");
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.query()).isEqualTo("a=b%20c&d=%E4%BD%A0");
        assertThat(JSON.readTree(request.body())).isEqualTo(body);
        assertThat(request.headers().get("authorization")).containsExactly("Bearer placeholder-token");
        assertThat(request.headers().get("content-type")).singleElement().asString().startsWith("application/json");
        assertThat(request.headers().get("content-length")).containsExactly(String.valueOf(request.body().length));
        assertThat(request.headers().keySet()).allSatisfy(name -> assertThat(name).isEqualTo(name.toLowerCase()));
    }

    @Test
    void aRequestWithoutBodyIsHandedAnEmptyOne() {
        serve(request -> json(200, "{}"));

        String answer = client.get().uri(URI.create("plugin://workbuddy/wb-1/v1/models"))
            .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));

        assertThat(answer).isEqualTo("{}");
        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/v1/models");
        assertThat(request.query()).isNull();
        assertThat(request.body()).isEmpty();
    }

    @Test
    void theAccountIdIsDecodedAndOnlyTheFirstSegmentIsTheAccount() {
        serve(request -> json(200, "{}"));

        post("plugin://workbuddy/a%2Fb%20c%2Bd/v1/models/gpt%2F4", "x").block(Duration.ofSeconds(30));

        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.accountId()).as("%2F stays inside the segment and + is a plus").isEqualTo("a/b c+d");
        assertThat(request.path()).as("as it was written").isEqualTo("/v1/models/gpt%2F4");
    }

    @Test
    void aBaseUrlThatEndsAtTheAccountIsTheRootPath() {
        serve(request -> json(200, "{}"));

        client.get().uri(URI.create("plugin://workbuddy/wb-1")).retrieve().toBodilessEntity().block(Duration.ofSeconds(30));
        client.get().uri(URI.create("plugin://workbuddy/wb-1/")).retrieve().toBodilessEntity().block(Duration.ofSeconds(30));

        assertThat(received).extracting(PluginUpstreamRequest::path).containsExactly("/", "/");
        assertThat(received).extracting(PluginUpstreamRequest::accountId).containsExactly("wb-1", "wb-1");
    }

    @Test
    void theSchemeAndTheOwnerAreMatchedWithoutRegardToCase() {
        serve(request -> json(200, "{}"));

        client.get().uri(URI.create("PLUGIN://workbuddy/wb-1/v1/x")).retrieve().toBodilessEntity().block(Duration.ofSeconds(30));
        client.get().uri(URI.create("Plugin://WorkBuddy/wb-2/v1/x")).retrieve().toBodilessEntity().block(Duration.ofSeconds(30));

        assertThat(received).extracting(PluginUpstreamRequest::accountId).containsExactly("wb-1", "wb-2");
    }

    @Test
    void theRequestHeadersAreExactlyWhatWasSetAndTheCookiesJoinTheCookieHeader() {
        serve(request -> json(200, "{}"));

        client.get().uri(URI.create("plugin://workbuddy/wb-1/v1/x"))
            .header("X-Request-Id", "r-1", "r-2")
            .cookie("sid", "abc").cookie("theme", "dark")
            .retrieve().toBodilessEntity().block(Duration.ofSeconds(30));

        PluginUpstreamRequest request = received.getFirst();
        assertThat(request.headers().get("x-request-id")).containsExactly("r-1", "r-2");
        assertThat(request.headers().get("cookie")).containsExactly("sid=abc; theme=dark");
    }

    // ---- what the caller reads back ----

    @Test
    void theStatusTheHeadersAndAJsonBodyComeBackAsAnyUpstreamsDo() {
        serve(request -> Flux.just(
            head(200, "Content-Type", "application/json", "Set-Cookie", "a=1", "Set-Cookie", "b=2", "X-Custom", "yes"),
            data("{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}")));

        AtomicReference<ClientResponse.Headers> seen = new AtomicReference<>();
        JsonNode body = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions")).bodyValue("{}")
            .exchangeToMono(response -> {
                seen.set(response.headers());
                assertThat(response.statusCode().value()).isEqualTo(200);
                return response.bodyToMono(JsonNode.class);
            }).block(Duration.ofSeconds(30));

        assertThat(body.path("choices").path(0).path("message").path("content").asString("")).isEqualTo("OK");
        assertThat(seen.get().asHttpHeaders().get("set-cookie")).containsExactly("a=1", "b=2");
        assertThat(seen.get().asHttpHeaders().getFirst("X-CUSTOM")).isEqualTo("yes");
        assertThat(seen.get().contentType()).hasValueSatisfying(type -> assertThat(type).isEqualTo(MediaType.APPLICATION_JSON));
    }

    @Test
    void everyStatusIsPassedOnWithItsHeadersAndBody() {
        for (int status : new int[] {400, 401, 402, 403, 404, 422, 429, 500, 502, 503}) {
            hub.revoke("workbuddy");
            serve(request -> Flux.just(head(status, "Retry-After", "7"), data("{\"error\":{\"message\":\"" + status + "\"}}")));

            AtomicReference<Integer> code = new AtomicReference<>();
            AtomicReference<String> retryAfter = new AtomicReference<>();
            String body = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions")).bodyValue("{}")
                .exchangeToMono(response -> {
                    code.set(response.statusCode().value());
                    retryAfter.set(response.headers().asHttpHeaders().getFirst("retry-after"));
                    return response.bodyToMono(String.class);
                }).block(Duration.ofSeconds(30));

            assertThat(code.get()).isEqualTo(status);
            assertThat(retryAfter.get()).isEqualTo("7");
            assertThat(body).contains("\"" + status + "\"");
        }
    }

    @Test
    void aBodyInManyChunksArrivesWholeAndWithTheChunkBoundariesTheServerSentCutMidEvent() {
        List<String> chunks = List.of("data: {\"a\":", "1}\n\nda", "ta: {\"a\":2}\n\n", "data: [DONE]\n\n");
        serve(request -> Flux.concat(Flux.just(head(200, "Content-Type", "text/event-stream")),
            Flux.fromIterable(chunks).map(PluginUpstreamTransportTest::data)));

        List<String> read = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions")).bodyValue("{}")
            .exchangeToFlux(response -> response.bodyToFlux(DataBuffer.class).map(buffer -> {
                try {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    return new String(bytes, StandardCharsets.UTF_8);
                } finally {
                    DataBufferUtils.release(buffer);
                }
            })).collectList().block(Duration.ofSeconds(30));

        assertThat(read).isEqualTo(chunks);
    }

    @Test
    void theBodyIsDeliveredAsThePluginSendsItNotWhenItIsDone() {
        Sinks.Many<PluginWireEvent> events = Sinks.many().unicast().onBackpressureBuffer();
        serve(request -> events.asFlux());

        Flux<String> read = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions")).bodyValue("{}")
            .exchangeToFlux(response -> response.bodyToFlux(DataBuffer.class).map(buffer -> {
                try {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    return new String(bytes, StandardCharsets.UTF_8);
                } finally {
                    DataBufferUtils.release(buffer);
                }
            }));

        StepVerifier.create(read)
            .then(() -> {
                events.tryEmitNext(head(200, "Content-Type", "text/event-stream"));
                events.tryEmitNext(data("first"));
            })
            .expectNext("first")
            .then(() -> events.tryEmitNext(data("second")))
            .expectNext("second")
            .then(events::tryEmitComplete)
            .verifyComplete();
    }

    // ---- failing before the plugin has the request ----

    @Test
    void aPluginThatIsNotRegisteredIsUnavailableAndNothingWasSent() {
        Throwable failure = failureOf(post("plugin://workbuddy/wb-1/v1/chat/completions", "{}"));

        assertThat(failure).as("the failure itself and not a wrapper of it").isInstanceOf(EgressException.class);
        EgressException egress = (EgressException) failure;
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE.message());
        assertThat(received).isEmpty();
    }

    @Test
    void aPluginThatWasRevokedIsUnavailableFromThenOn() {
        serve(request -> json(200, "{}"));
        assertThat(post("plugin://workbuddy/wb-1/v1/x", "{}").block(Duration.ofSeconds(30))).isEqualTo("{}");

        hub.revoke("workbuddy");

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
        assertThat(received).hasSize(1);
    }

    @Test
    void aUrlThatNamesNoAccountHasNobodyToAskAndNothingIsSent() {
        serve(request -> json(200, "{}"));

        for (String url : List.of("plugin://workbuddy", "plugin://workbuddy/", "plugin://workbuddy//v1/chat/completions",
            "plugin://workbuddy/%20/v1/x", "plugin://workbuddy?x=1")) {
            EgressException egress = (EgressException) failureOf(post(url, "{}"));
            assertThat(egress.failure()).as(url).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
            assertThat(egress.requestMayHaveBeenSent()).as(url).isFalse();
        }
        assertThat(received).isEmpty();
    }

    @Test
    void aBodyOverTheLimitIsRefusedBeforeThePluginHearsOfIt() {
        PluginUpstreamTransport small = new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofSeconds(30), 1024);
        WebClient limited = ProductionWebClients.builder().filter(small.filter()).build();
        serve(request -> json(200, "{}"));

        byte[] atTheLimit = new byte[1024];
        assertThat(limited.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).contentType(MediaType.APPLICATION_OCTET_STREAM)
            .bodyValue(atTheLimit).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30))).isEqualTo("{}");
        assertThat(received.getFirst().body()).hasSize(1024);

        Throwable failure = catchThrowable(limited.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x"))
            .contentType(MediaType.APPLICATION_OCTET_STREAM).bodyValue(new byte[1025]).retrieve().bodyToMono(String.class));

        EgressException egress = (EgressException) failure;
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).as("it never reached the plugin").isFalse();
        assertThat(received).as("only the request at the limit was handed over").hasSize(1);
    }

    @Test
    void theLimitIsSixtyFourMebibytesAndAStreamOverItIsRefusedWithoutBeingHeldWhole() {
        assertThat(PluginUpstreamTransport.MAX_REQUEST_BODY_BYTES).isEqualTo(64L * 1024 * 1024);
        serve(request -> json(200, "{}"));
        byte[] mebibyte = new byte[1024 * 1024];

        // 65 chunks of 1 MiB, produced one by one: 64 MiB are accepted, the 65th is one byte too many.
        Throwable failure = catchThrowable(client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x"))
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .body(BodyInserters.fromDataBuffers(Flux.range(0, 65).<DataBuffer>map(index -> DefaultDataBufferFactory.sharedInstance.wrap(mebibyte))))
            .retrieve().bodyToMono(String.class));

        EgressException egress = (EgressException) failure;
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
        assertThat(received).isEmpty();
    }

    @Test
    void aRequestThatIsNotForAPluginGoesOnToTheNextFilterAndAPluginRequestDoesNot() {
        AtomicInteger next = new AtomicInteger();
        WebClient chained = WebClient.builder()
            .exchangeFunction(request -> {
                next.incrementAndGet();
                return Mono.just(ClientResponse.create(HttpStatus.OK, ProductionWebClients.strategies()).body("from-next").build());
            })
            .filter(transport.filter())
            .build();
        serve(request -> Flux.just(head(200), data("from-plugin")));

        assertThat(chained.get().uri("https://example.com/x").retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30)))
            .isEqualTo("from-next");
        assertThat(chained.get().uri("http://127.0.0.1:1/x").retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30)))
            .isEqualTo("from-next");
        assertThat(next).hasValue(2);

        assertThat(chained.get().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).retrieve().bodyToMono(String.class)
            .block(Duration.ofSeconds(30))).isEqualTo("from-plugin");
        assertThat(next).as("the plugin request never reached the next filter").hasValue(2);
    }

    // ---- failing once the plugin has the request ----

    @Test
    void aPluginThatFailsBeforeItsHeadMayHaveHadTheRequestSoItIsNotSentOnAndSaysNothingOfWhy() {
        serve(request -> Flux.error(new IllegalStateException("the remote said: token sk-secret-1234 is invalid")));

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/chat/completions", "{}"));

        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message()).doesNotContain("sk-secret");
        assertThat(received).hasSize(1);
    }

    @Test
    void aPluginThatAnswersWithNothingHasNotAnswered() {
        serve(request -> Flux.empty());

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aPluginThatThrowsOrReturnsNothingAtAllHasFailedToo() {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                throw new IllegalStateException("boom sk-secret");
            }
        });
        EgressException thrown = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));
        assertThat(thrown.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(thrown.requestMayHaveBeenSent()).isTrue();
        assertThat(thrown.getMessage()).doesNotContain("sk-secret");

        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return null;
            }
        });
        EgressException nothing = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));
        assertThat(nothing.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(nothing.requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aPluginThatBeginsWithBodyAndNoStatusHasNotAnswered() {
        serve(request -> Flux.just(data("no status line")));

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aPluginThatSaysNothingForTooLongHasNotAnswered() {
        PluginUpstreamTransport impatient = new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofMillis(200));
        WebClient quick = ProductionWebClients.builder().filter(impatient.filter()).build();
        serve(request -> Flux.never());

        Throwable failure = catchThrowable(quick.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
            .retrieve().bodyToMono(String.class));

        EgressException egress = (EgressException) failure;
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aFailureAfterTheHeadIsTheFailureOfReadingTheBodyAndTheAnswerThatWasGivenStaysGiven() {
        serve(request -> Flux.concat(
            Flux.just(head(200, "Content-Type", "text/plain"), data("partial")),
            Flux.error(new IllegalStateException("the remote closed: sk-secret"))));

        AtomicReference<Integer> status = new AtomicReference<>();
        Throwable failure = catchThrowable(client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/chat/completions"))
            .bodyValue("{}").exchangeToMono(response -> {
                status.set(response.statusCode().value());
                return response.bodyToMono(String.class);
            }));

        assertThat(status.get()).isEqualTo(200);
        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
        assertThat(egress.getMessage()).doesNotContain("sk-secret");
    }

    @Test
    void aFailureThatCameBeforeAnyoneReadTheBodyIsStillTheFailureOfTheBody() {
        serve(request -> Flux.concat(Flux.just(head(200)), Flux.error(new IllegalStateException("gone"))));

        Throwable failure = catchThrowable(client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
            .exchangeToMono(response -> Mono.delay(Duration.ofMillis(200)).then(response.bodyToMono(String.class))));

        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aPluginThatSendsASecondStatusLineCutsTheBodyShort() {
        serve(request -> Flux.just(head(200), data("one"), head(500), data("two")));

        Throwable failure = catchThrowable(client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
            .exchangeToMono(response -> response.bodyToMono(String.class)));

        EgressException egress = EgressException.find(failure);
        assertThat(egress).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
    }

    @Test
    void aPluginThatStopsTalkingAfterTheHeadCutsTheBodyShort() {
        PluginUpstreamTransport impatient = new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), Duration.ofMillis(300));
        WebClient quick = ProductionWebClients.builder().filter(impatient.filter()).build();
        serve(request -> Flux.concat(Flux.just(head(200), data("start")), Flux.never()));

        Throwable failure = catchThrowable(quick.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
            .exchangeToMono(response -> response.bodyToMono(String.class)));

        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
    }

    // ---- going away ----

    @Test
    void aCallerThatGivesUpWhileWaitingForTheHeadCancelsThePlugin() throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        serve(request -> {
            handled.countDown();
            return Flux.<PluginWireEvent>never().doOnCancel(() -> cancelled.set(true));
        });

        StepVerifier.create(post("plugin://workbuddy/wb-1/v1/x", "{}"))
            .then(() -> awaitLatch(handled))
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertEventually(cancelled);
    }

    @Test
    void aCallerThatStopsReadingTheBodyCancelsThePlugin() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Sinks.Many<PluginWireEvent> events = Sinks.many().unicast().onBackpressureBuffer();
        serve(request -> events.asFlux().doOnCancel(() -> cancelled.set(true)));
        events.tryEmitNext(head(200));
        events.tryEmitNext(data("one\n"));

        StepVerifier.create(client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
                .exchangeToFlux(response -> response.bodyToFlux(String.class)))
            .expectNext("one")
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertEventually(cancelled);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void assertEventually(AtomicBoolean flag) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!flag.get() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(flag.get()).isTrue();
    }

    @Test
    void thePluginIsAskedOnAThreadThatMayBlock() {
        AtomicReference<String> thread = new AtomicReference<>();
        serve(request -> {
            thread.set(Thread.currentThread().getName());
            return json(200, "{}");
        });

        post("plugin://workbuddy/wb-1/v1/x", "{}").block(Duration.ofSeconds(30));

        assertThat(thread.get()).as("not the thread that called").isNotEqualTo(Thread.currentThread().getName());
        assertThat(thread.get()).startsWith("boundedElastic");
    }

    @Test
    void readingTheBodyAsAFluxOfAFailedPluginFailsWithTheSameFailure() {
        serve(request -> Flux.error(new IllegalStateException("x")));

        Throwable failure = failureOf(client.get().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).retrieve().bodyToFlux(String.class));

        assertThat(EgressException.find(failure)).isNotNull();
    }

    // ---- a call lasts as long as the registration it was handed to ----

    /** The body of an answer, chunk by chunk as it arrives, each buffer released once its bytes are read. */
    private Flux<String> readChunks(String url) {
        return client.post().uri(URI.create(url)).bodyValue("{}").exchangeToFlux(response -> response.bodyToFlux(DataBuffer.class).map(buffer -> {
            try {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            } finally {
                DataBufferUtils.release(buffer);
            }
        }));
    }

    private static void awaitCount(AtomicInteger counter, int atLeast) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (counter.get() < atLeast && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(counter.get()).isGreaterThanOrEqualTo(atLeast);
    }

    private void assertNoCallsLeftSoon() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (hub.callsInFlight("workbuddy") > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(hub.callsInFlight("workbuddy")).as("calls still open").isZero();
    }

    /** What ends a registration: the way the runtime does it, the plugin itself, or another upstream under its name. */
    private enum Ending {
        REVOKED, UNREGISTERED, REPLACED
    }

    private PluginUpstream registered;

    private void end(Ending how) {
        switch (how) {
            case REVOKED -> hub.revoke("workbuddy");
            case UNREGISTERED -> hub.unregister(registered);
            case REPLACED -> hub.register("workbuddy", "WorkBuddy", request -> json(200, "{\"new\":true}"));
        }
    }

    private void serveAndRemember(Function<PluginUpstreamRequest, Flux<PluginWireEvent>> behaviour) {
        registered = new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                received.add(request);
                return behaviour.apply(request);
            }
        };
        hub.register("workbuddy", "WorkBuddy", registered);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Ending.class)
    void whenThePluginIsGoneWhileItStreamsAnAnswerTheReaderFailsPromptlyAndThePluginIsCancelled(Ending how) throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger seen = new AtomicInteger();
        serveAndRemember(request -> Flux.concat(Flux.just(head(200, "Content-Type", "text/plain")),
            Flux.interval(Duration.ofMillis(40)).map(tick -> data("t" + tick + ";"))).doOnCancel(() -> cancelled.set(true)));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        readChunks("plugin://workbuddy/wb-1/v1/x").subscribe(chunk -> seen.incrementAndGet(), error -> {
            failure.set(error);
            ended.countDown();
        }, ended::countDown);
        awaitCount(seen, 3);

        long start = System.nanoTime();
        end(how);

        assertThat(ended.await(10, TimeUnit.SECONDS)).as("the reader does not wait for the timeout (30 s) to be told").isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        EgressException egress = EgressException.find(failure.get());
        assertThat(egress).as("%s", failure.get()).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).as("it was answering: it may have been served").isTrue();
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message());
        assertEventually(cancelled);
        assertNoCallsLeftSoon();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Ending.class)
    void whenThePluginIsGoneBeforeItHasAnsweredTheWaitingRequestFailsAtOnce(Ending how) throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        serveAndRemember(request -> {
            handled.countDown();
            return Flux.<PluginWireEvent>never().doOnCancel(() -> cancelled.set(true));
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        post("plugin://workbuddy/wb-1/v1/x", "{}").subscribe(answer -> ended.countDown(), error -> {
            failure.set(error);
            ended.countDown();
        });
        awaitLatch(handled);
        assertThat(hub.callsInFlight("workbuddy")).isEqualTo(1);

        end(how);

        assertThat(ended.await(10, TimeUnit.SECONDS)).as("not at the timeout").isTrue();
        EgressException egress = EgressException.find(failure.get());
        assertThat(egress).as("%s", failure.get()).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).as("the plugin had the request").isTrue();
        assertEventually(cancelled);
        assertNoCallsLeftSoon();
    }

    @Test
    void aPluginThatIsReplacedServesTheNextRequestWithTheNewUpstreamAndTheOldOnesCallsAreTheOnesThatEnd() {
        serveAndRemember(request -> Flux.concat(Flux.just(head(200)), Flux.never()));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        readChunks("plugin://workbuddy/wb-1/v1/old").subscribe(chunk -> { }, failure::set);

        end(Ending.REPLACED);

        assertThat(post("plugin://workbuddy/wb-2/v1/new", "{}").block(Duration.ofSeconds(30))).isEqualTo("{\"new\":true}");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (failure.get() == null && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(EgressException.find(failure.get())).isNotNull();
    }

    @Test
    void anAnswerThatWasCompleteIsNotMadeAFailureByAnEndingThatComesAfterIt() {
        serve(request -> json(200, "{\"complete\":true}"));
        String answer = post("plugin://workbuddy/wb-1/v1/x", "{}").block(Duration.ofSeconds(30));

        hub.revoke("workbuddy");

        assertThat(answer).isEqualTo("{\"complete\":true}");
        assertThat(hub.callsInFlight("workbuddy")).isZero();
    }

    @Test
    void aCallIsCountedFromTheStartOfHandleToTheEndOfTheFlux() throws Exception {
        CountDownLatch inHandle = new CountDownLatch(1);
        CountDownLatch leaveHandle = new CountDownLatch(1);
        Sinks.Many<PluginWireEvent> events = Sinks.many().unicast().onBackpressureBuffer();
        AtomicInteger calls = new AtomicInteger();
        serve(request -> {
            if (calls.incrementAndGet() == 1) {
                inHandle.countDown();
                awaitLatch(leaveHandle);
                return events.asFlux();
            }
            return json(200, "{}");
        });
        assertThat(hub.callsInFlight("workbuddy")).isZero();

        Mono<String> first = post("plugin://workbuddy/wb-1/v1/x", "{}");
        first.subscribe(answer -> { }, error -> { });
        awaitLatch(inHandle);
        assertThat(hub.callsInFlight("workbuddy")).as("while handle() itself is running").isEqualTo(1);

        post("plugin://workbuddy/wb-2/v1/x", "{}").block(Duration.ofSeconds(30));
        assertThat(hub.callsInFlight("workbuddy")).as("the second call ended with its answer, the first is still open").isEqualTo(1);

        leaveHandle.countDown();
        events.tryEmitNext(head(200));
        events.tryEmitNext(data("body"));
        events.tryEmitComplete();
        assertNoCallsLeftSoon();
        assertThat(hub.awaitNoCalls("workbuddy", Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void aCallThatTheCallerGaveUpOnIsNoLongerCounted() {
        CountDownLatch handled = new CountDownLatch(1);
        serve(request -> {
            handled.countDown();
            return Flux.<PluginWireEvent>never();
        });

        StepVerifier.create(post("plugin://workbuddy/wb-1/v1/x", "{}"))
            .then(() -> awaitLatch(handled))
            .then(() -> assertThat(hub.callsInFlight("workbuddy")).isEqualTo(1))
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertNoCallsLeftSoon();
    }

    // ---- a plugin whose code throws what code that is gone or broken throws ----

    private static Stream<Throwable> whatBrokenPluginCodeThrows() {
        return Stream.of(new NoClassDefFoundError("dev/starry/workbuddy/ModelCache"), new AbstractMethodError("handle"),
            new StackOverflowError(), new AssertionError("broken invariant sk-secret"), new IllegalStateException("boom sk-secret"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("whatBrokenPluginCodeThrows")
    void whateverHandleThrowsFailsTheRequestAtOnceAndNotAtTheTimeout(Throwable thrown) {
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                if (thrown instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw (Error) thrown;
            }
        });

        long start = System.nanoTime();
        Throwable failure = failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("the timeout is 30 s").isLessThan(Duration.ofSeconds(10));
        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message()).doesNotContain("sk-secret");
        assertThat(egress.getCause()).isSameAs(thrown);
        assertThat(hub.callsInFlight("workbuddy")).as("the call that threw is not left open").isZero();
    }

    @Test
    void aPluginThatThrewNoClassDefFoundErrorDoesNotStopTheNextRequestFromBeingServed() {
        AtomicInteger calls = new AtomicInteger();
        serve(request -> {
            if (calls.incrementAndGet() == 1) {
                throw new NoClassDefFoundError("dev/starry/workbuddy/ModelCache");
            }
            return json(200, "{\"second\":true}");
        });

        assertThat(failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"))).isNotNull();

        assertThat(post("plugin://workbuddy/wb-1/v1/x", "{}").block(Duration.ofSeconds(30))).isEqualTo("{\"second\":true}");
    }

    // ---- a plugin whose flux throws what broken code throws, after handle() has returned it ----

    /** Where in its flux the plugin's code throws. */
    private enum Where {
        /** When the flux is subscribed (a {@code Flux.defer} whose supplier is gone). */
        DEFER,
        /** After the flux has handed its subscription over. */
        CREATE,
        /** When the first event is asked for. */
        MAP,
        /** In the code that runs when events are asked for. */
        REQUEST_HOOK,
        /** After the Head has been given: when the body is read. */
        AFTER_THE_HEAD,
        /** When it is asked for more, long after the call that subscribed to it has returned (the Head came from a thread of the plugin's own). */
        LATE_DEMAND
    }

    private static Stream<Arguments> troubleInTheFlux() {
        // Reactor swallows what a doOnRequest hook throws unless it takes it for fatal, so only the fatal ones are trouble there.
        return Stream.of(Where.values()).flatMap(where -> whatBrokenPluginCodeThrows()
            .filter(thrown -> where != Where.REQUEST_HOOK || thrown instanceof LinkageError || thrown instanceof StackOverflowError)
            .map(thrown -> Arguments.of(where, thrown)));
    }

    private static void throwIt(Throwable thrown) {
        if (thrown instanceof RuntimeException runtime) {
            throw runtime;
        }
        throw (Error) thrown;
    }

    private static Flux<PluginWireEvent> fluxThatThrows(Where where, Throwable thrown) {
        return switch (where) {
            case DEFER -> Flux.defer(() -> {
                throwIt(thrown);
                return Flux.<PluginWireEvent>empty();
            });
            case CREATE -> Flux.<PluginWireEvent>create(sink -> throwIt(thrown));
            case MAP -> Flux.just(head(200)).map(event -> {
                throwIt(thrown);
                return event;
            });
            case REQUEST_HOOK -> Flux.just(head(200)).doOnRequest(requested -> throwIt(thrown));
            case AFTER_THE_HEAD -> Flux.just(head(200), data("part")).map(event -> {
                if (event instanceof PluginWireEvent.Data) {
                    throwIt(thrown);
                }
                return event;
            });
            case LATE_DEMAND -> new Flux<PluginWireEvent>() {
                @Override
                public void subscribe(reactor.core.CoreSubscriber<? super PluginWireEvent> actual) {
                    AtomicInteger asked = new AtomicInteger();
                    actual.onSubscribe(new org.reactivestreams.Subscription() {
                        @Override
                        public void request(long n) {
                            if (asked.getAndIncrement() > 0) {
                                throwIt(thrown);
                            }
                            // The Head comes from a thread of the plugin's own, once the first demand has long been answered: the demand
                            // that follows (for the body) is made from there, and it is no part of the call that subscribed to the flux.
                            Thread thread = new Thread(() -> actual.onNext(head(200)), "plugin-thread");
                            thread.setDaemon(true);
                            thread.start();
                        }

                        @Override
                        public void cancel() {
                        }
                    });
                }
            };
        };
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} {1}")
    @org.junit.jupiter.params.provider.MethodSource("troubleInTheFlux")
    void whateverThePluginsFluxThrowsFailsTheRequestAtOnceAndTheCallEndsWithIt(Where where, Throwable thrown) {
        serve(request -> fluxThatThrows(where, thrown));

        long start = System.nanoTime();
        Throwable failure;
        try {
            post("plugin://workbuddy/wb-1/v1/x", "{}").block(Duration.ofSeconds(5));
            failure = null;
        } catch (Throwable error) {
            failure = error;
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("not left to the timeout (30 s)").isLessThan(Duration.ofSeconds(5));
        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).as("the plugin had the request").isTrue();
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message()).doesNotContain("sk-secret");
        assertThat(hub.callsInFlight("workbuddy")).as("the call that threw is not left open").isZero();
        assertThat(received).hasSize(1);
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} {1}")
    @org.junit.jupiter.params.provider.MethodSource("troubleInTheFlux")
    void aPluginWhoseFluxThrewCanBeStoppedAtOnceAndTheNextRequestIsServed(Where where, Throwable thrown) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        serve(request -> calls.incrementAndGet() == 1 ? fluxThatThrows(where, thrown) : json(200, "{\"second\":true}"));

        assertThat(catchOrNull(post("plugin://workbuddy/wb-1/v1/x", "{}"))).isNotNull();

        assertThat(hub.awaitNoCalls("workbuddy", Duration.ofSeconds(5))).as("nothing for the runtime to wait for").isTrue();
        assertThat(post("plugin://workbuddy/wb-2/v1/x", "{}").block(Duration.ofSeconds(5))).isEqualTo("{\"second\":true}");
        assertThat(hub.awaitNoCalls("workbuddy", Duration.ofSeconds(5))).isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("whatBrokenPluginCodeThrows")
    void aFluxThatThrewWhenItWasAskedForEventsIsCancelledSoThatItReleasesWhatItHolds(Throwable thrown) {
        AtomicBoolean cancelled = new AtomicBoolean();
        serve(request -> Flux.just(head(200), data("part")).doOnCancel(() -> cancelled.set(true)).map(event -> {
            if (event instanceof PluginWireEvent.Data) {
                throwIt(thrown);
            }
            return event;
        }));

        assertThat(catchOrNull(post("plugin://workbuddy/wb-1/v1/x", "{}"))).isNotNull();

        assertEventually(cancelled);
        assertNoCallsLeftSoon();
    }

    private static Throwable catchOrNull(Mono<?> call) {
        try {
            call.block(Duration.ofSeconds(5));
            return null;
        } catch (Throwable thrown) {
            return thrown;
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("whatBrokenPluginCodeThrows")
    void aPluginThatThrowsWhenItsFluxIsCancelledStillLetsTheCallEnd(Throwable thrown) throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        serveAndRemember(request -> {
            handled.countDown();
            return Flux.<PluginWireEvent>never().doOnCancel(() -> {
                cancelled.set(true);
                throwIt(thrown);
            });
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        post("plugin://workbuddy/wb-1/v1/x", "{}").subscribe(answer -> ended.countDown(), error -> {
            failure.set(error);
            ended.countDown();
        });
        awaitLatch(handled);
        assertThat(hub.callsInFlight("workbuddy")).isEqualTo(1);

        end(Ending.REVOKED);

        assertThat(ended.await(10, TimeUnit.SECONDS)).as("the reader is told, not left to the timeout").isTrue();
        assertThat(EgressException.find(failure.get())).isNotNull();
        assertEventually(cancelled);
        assertThat(hub.awaitNoCalls("workbuddy", Duration.ofSeconds(5))).as("what the plugin said to being cancelled does not hold the call").isTrue();
    }

    @Test
    void aCallerThatGivesUpOnAPluginThatThrowsWhenCancelledStillEndsTheCall() {
        CountDownLatch handled = new CountDownLatch(1);
        serve(request -> {
            handled.countDown();
            return Flux.<PluginWireEvent>never().doOnCancel(() -> throwIt(new NoClassDefFoundError("dev/starry/workbuddy/Late")));
        });

        StepVerifier.create(post("plugin://workbuddy/wb-1/v1/x", "{}"))
            .then(() -> awaitLatch(handled))
            .then(() -> assertThat(hub.callsInFlight("workbuddy")).isEqualTo(1))
            .thenCancel()
            .verify(Duration.ofSeconds(30));

        assertNoCallsLeftSoon();
    }

    @Test
    void aFluxThatHandsOverItsSubscriptionTwiceOrAfterTheCallFailedIsHeardOnceAndNoMore() {
        AtomicInteger cancelledExtra = new AtomicInteger();
        serve(request -> new Flux<PluginWireEvent>() {
            @Override
            public void subscribe(reactor.core.CoreSubscriber<? super PluginWireEvent> actual) {
                actual.onSubscribe(reactor.core.publisher.Operators.emptySubscription());
                // A second subscription, as Reactor adds one when a subscribe throws: it is cancelled, not passed on.
                actual.onSubscribe(new org.reactivestreams.Subscription() {
                    @Override
                    public void request(long n) { }

                    @Override
                    public void cancel() {
                        cancelledExtra.incrementAndGet();
                    }
                });
                actual.onError(new IllegalStateException("late failure"));
                actual.onError(new IllegalStateException("and another"));
            }
        });

        Throwable failure = catchOrNull(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(EgressException.find(failure)).isNotNull();
        assertThat(cancelledExtra.get()).as("the second subscription is cancelled").isEqualTo(1);
        assertThat(hub.callsInFlight("workbuddy")).isZero();
    }

    // ---- the registration ends between the check that precedes a call and the call ----

    @Test
    void aCallThatBeginsAfterTheRegistrationEndedAndTheRuntimeFoundNoCallOpenNeverEntersThePluginsCode() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        serve(request -> {
            handled.incrementAndGet();
            return Flux.never();
        });
        AtomicBoolean armed = new AtomicBoolean(true);
        CountDownLatch handedToAnotherThread = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch taskDone = new CountDownLatch(1);
        // The call is handed to another thread when it is subscribed, and that thread is kept waiting: the plugin is stopped meanwhile,
        // and the runtime, finding no call open, goes on to unload its classes. Then the thread goes on.
        reactor.core.scheduler.Schedulers.onScheduleHook("transport-test-late-call", task -> {
            if (!task.getClass().getName().contains("SubscribeOn") || !armed.compareAndSet(true, false)) {
                return task;
            }
            handedToAnotherThread.countDown();
            return () -> {
                boolean waiting = true;
                while (waiting) {
                    try {
                        go.await();
                        waiting = false;
                    } catch (InterruptedException cancelled) {
                        // The request is cancelled as the registration ends; the task still comes late, which is the point.
                    }
                }
                try {
                    task.run();
                } finally {
                    taskDone.countDown();
                }
            };
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        boolean runtimeFoundNoCall;
        try {
            post("plugin://workbuddy/wb-1/v1/x", "{}").subscribe(answer -> ended.countDown(), error -> {
                failure.set(error);
                ended.countDown();
            });
            awaitLatch(handedToAnotherThread);
            hub.revoke("workbuddy");
            runtimeFoundNoCall = hub.awaitNoCalls("workbuddy", Duration.ofSeconds(5));
            go.countDown();
            assertThat(ended.await(10, TimeUnit.SECONDS)).as("the request ends").isTrue();
            assertThat(taskDone.await(10, TimeUnit.SECONDS)).as("and the thread that was kept waiting has gone through its task").isTrue();
        } finally {
            go.countDown();
            reactor.core.scheduler.Schedulers.resetOnScheduleHook("transport-test-late-call");
        }

        assertThat(runtimeFoundNoCall).as("the runtime had nothing to wait for, so it would have unloaded").isTrue();
        assertThat(handled.get()).as("so the plugin's code must not run").isZero();
        assertThat(EgressException.find(failure.get())).as("%s", failure.get()).isNotNull();
        assertThat(hub.callsInFlight("workbuddy")).isZero();
    }

    @Test
    void aRegistrationThatEndsAfterItWasLookedUpIsRefusedBeforeAnythingIsHandedToAnotherThread() {
        // The hub that ends the registration just after the transport has found it: nothing is subscribed, and nothing scheduled.
        AtomicBoolean endOnLookup = new AtomicBoolean();
        AtomicInteger lookups = new AtomicInteger();
        PluginUpstreamHub racing = new PluginUpstreamHub() {
            @Override
            public java.util.Optional<Entry> byOwner(String owner) {
                java.util.Optional<Entry> found = super.byOwner(owner);
                // The transport looks the plugin up once before it encodes the body and once when it dispatches.
                if (endOnLookup.get() && lookups.incrementAndGet() == 2) {
                    revoke("workbuddy");
                }
                return found;
            }
        };
        AtomicInteger handled = new AtomicInteger();
        racing.register("workbuddy", "WorkBuddy", request -> {
            handled.incrementAndGet();
            return Flux.never();
        });
        WebClient racingClient = ProductionWebClients.builder()
            .filter(new PluginUpstreamTransport(racing, ProductionWebClients.strategies(), Duration.ofSeconds(30)).filter()).build();
        AtomicInteger scheduled = new AtomicInteger();
        reactor.core.scheduler.Schedulers.onScheduleHook("transport-test-early-check", task -> {
            if (task.getClass().getName().contains("SubscribeOn")) {
                scheduled.incrementAndGet();
            }
            return task;
        });
        Throwable failure;
        try {
            endOnLookup.set(true);
            failure = catchOrNull(racingClient.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue("{}")
                .exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")));
        } finally {
            reactor.core.scheduler.Schedulers.resetOnScheduleHook("transport-test-early-check");
        }

        assertThat(lookups.get()).as("the registration ended at the lookup that precedes the call").isEqualTo(2);
        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
        assertThat(handled.get()).isZero();
        assertThat(scheduled.get()).as("no thread was asked to start a call that could not begin").isZero();
        assertThat(racing.callsInFlight("workbuddy")).isZero();
    }

    // ---- whether the request of a plugin to a remote server may have been sent ----

    private PluginUpstream failingWith(Throwable failure, boolean afterTheHead) {
        return new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return afterTheHead ? Flux.concat(Flux.just(head(200), data("part")), Flux.<PluginWireEvent>error(failure)) : Flux.<PluginWireEvent>error(failure);
            }
        };
    }

    private static Stream<Arguments> failuresOfAPluginBeforeItsHead() {
        PluginEgressException notSent = new PluginEgressException("The request did not reach the remote server.", false, new java.net.ConnectException("refused: 10.1.2.3"));
        PluginEgressException mayBeSent = new PluginEgressException("The remote server gave no answer, and the request may have reached it.", true,
            new java.net.SocketTimeoutException("Read timed out"));
        return Stream.of(
            Arguments.of("its own not-sent failure", notSent, false),
            Arguments.of("a failure that wraps a not-sent one", new IllegalStateException("could not call the remote", notSent), false),
            Arguments.of("a failure that wraps one deeper", new RuntimeException("a", new RuntimeException("b", notSent)), false),
            Arguments.of("its own may-have-been-sent failure", mayBeSent, true),
            Arguments.of("a wrapped may-have-been-sent failure", new IllegalStateException("x", mayBeSent), true),
            Arguments.of("no egress failure at all", new IllegalStateException("something else"), true),
            Arguments.of("a refused connection it did not turn into the egress failure", new java.net.ConnectException("refused"), true));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("failuresOfAPluginBeforeItsHead")
    void aPluginFailureBeforeItsHeadIsNotSentOnlyWhenItProvesItsRemoteRequestNeverLeft(String description, Throwable failure, boolean mayHaveBeenSent) {
        hub.register("workbuddy", "WorkBuddy", failingWith(failure, false));

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(egress.requestMayHaveBeenSent()).isEqualTo(mayHaveBeenSent);
        assertThat(egress.getMessage()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED.message()).doesNotContain("10.1.2.3", "refused");
        assertThat(egress.getCause()).as("what the plugin failed with, for diagnostics").isSameAs(failure);
    }

    @Test
    void aPluginThatThrowsAFailureThatProvesNothingLeftIsNotSentToo() {
        PluginEgressException notSent = new PluginEgressException("The request did not reach the remote server.", false, null);
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                throw new IllegalStateException("could not call the remote", notSent);
            }
        });

        EgressException egress = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        assertThat(egress.requestMayHaveBeenSent()).isFalse();
    }

    @Test
    void afterTheHeadTheRequestWasSentWhateverTheFailureSays() {
        PluginEgressException notSent = new PluginEgressException("The request did not reach the remote server.", false, null);
        hub.register("workbuddy", "WorkBuddy", failingWith(notSent, true));

        Throwable failure = failureOf(post("plugin://workbuddy/wb-1/v1/x", "{}"));

        EgressException egress = EgressException.find(failure);
        assertThat(egress).as("%s", failure).isNotNull();
        assertThat(egress.requestMayHaveBeenSent()).as("an answer was begun: it is the answer that broke off").isTrue();
    }

    @Test
    void aPluginThatReachesTheRemoteServerThroughTheHostsEgressIsToldTheHostsWayAndTheHostReadsItTheSameWay() throws Exception {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        PluginEgressService egress = new PluginEgressService(ProductionWebClients.builder().build(),
            org.mockito.Mockito.mock(tech.starryapi.account.ProxyAccountRepository.class));
        // The plugin lets the failure of its egress call go out of its flux as it is.
        hub.register("workbuddy", "WorkBuddy", new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return egress.exchange(new PluginEgressRequest(null, null, "POST", URI.create("http://127.0.0.1:" + closedPort + "/v1/chat"), Map.of(),
                    request.body()));
            }
        });

        EgressException failure = (EgressException) failureOf(post("plugin://workbuddy/wb-1/v1/x", "{\"prompt\":\"hi\"}"));

        assertThat(failure.requestMayHaveBeenSent()).as("a refused connection: the same as the host's own request to a refused port").isFalse();
        assertThat(PluginEgressException.find(failure.getCause()).requestMayHaveBeenSent()).isFalse();
        assertThat(failure.getMessage()).doesNotContain("127.0.0.1");
    }

    // ---- what an open answer keeps of its request ----

    @Test
    void anAnswerThatStaysOpenHoldsNoCopyOfTheRequestItWasMadeFor() throws Exception {
        java.lang.ref.ReferenceQueue<PluginUpstreamRequest> queue = new java.lang.ref.ReferenceQueue<>();
        AtomicReference<java.lang.ref.WeakReference<PluginUpstreamRequest>> weak = new AtomicReference<>();
        CountDownLatch answered = new CountDownLatch(1);
        serve(request -> {
            weak.set(new java.lang.ref.WeakReference<>(request, queue));
            // The plugin keeps nothing of the request: it answers with a Head and holds the answer open.
            return Flux.concat(Flux.just(head(200)), Flux.<PluginWireEvent>never());
        });
        received.clear();
        byte[] big = new byte[2 * 1024 * 1024];
        java.util.Arrays.fill(big, (byte) 'x');

        reactor.core.Disposable open = client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).bodyValue(big)
            .exchangeToFlux(response -> {
                answered.countDown();
                return response.bodyToFlux(DataBuffer.class).doOnNext(DataBufferUtils::release);
            }).subscribe();
        try {
            awaitLatch(answered);
            // The test's own record of what the plugin was handed is the only strong reference there may be.
            received.clear();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (weak.get().get() != null && System.nanoTime() < deadline) {
                System.gc();
                Thread.sleep(50);
            }
            assertThat(weak.get().get()).as("the transport still holds the request of an answer that is open").isNull();
            assertThat(hub.callsInFlight("workbuddy")).as("the answer is open").isEqualTo(1);
        } finally {
            open.dispose();
        }
    }

    private static long usedHeapAfterCollecting() throws InterruptedException {
        for (int round = 0; round < 4; round++) {
            System.gc();
            Thread.sleep(150);
        }
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    @Test
    void manyAnswersThatStayOpenHoldNoCopyOfTheirRequestBodiesBetweenThem() throws Exception {
        int calls = 6;
        int mebibytes = 4;
        // Registered by hand: serve(...) keeps every request it is handed, which would be the heap that is measured.
        hub.register("workbuddy", "WorkBuddy", request -> Flux.concat(Flux.just(head(200)), Flux.<PluginWireEvent>never()));
        ObjectNode body = JSON.createObjectNode().put("content", "x".repeat(mebibytes * 1024 * 1024));
        // A first call that is let go again: the classes of the codecs are loaded, and nothing is held afterwards.
        client.post().uri(URI.create("plugin://workbuddy/wb-0/v1/x")).bodyValue(body).exchangeToFlux(response -> response.bodyToFlux(DataBuffer.class)
            .doOnNext(DataBufferUtils::release)).take(Duration.ofMillis(200)).blockLast(Duration.ofSeconds(30));
        long base = usedHeapAfterCollecting();
        AtomicInteger heads = new AtomicInteger();
        List<reactor.core.Disposable> open = new ArrayList<>();
        for (int call = 1; call <= calls; call++) {
            open.add(client.post().uri(URI.create("plugin://workbuddy/wb-" + call + "/v1/x")).bodyValue(body).exchangeToFlux(response -> {
                heads.incrementAndGet();
                return response.bodyToFlux(DataBuffer.class).doOnNext(DataBufferUtils::release);
            }).subscribe());
        }
        try {
            awaitCount(heads, calls);

            long retained = usedHeapAfterCollecting() - base;

            // Before the request was let go of, each of these held three to four times its body; the bodies of calls that are
            // open are nobody's any more once the plugin has had them. A quarter of a body each leaves room for what a call is.
            assertThat(retained).as("heap held by %d open answers of %d MiB request bodies", calls, mebibytes)
                .isLessThan((long) calls * mebibytes * 1024 * 1024 / 4);
        } finally {
            open.forEach(reactor.core.Disposable::dispose);
        }
    }

    @Test
    void aRequestBodyWrittenInManyChunksArrivesWholeAndInOrder() {
        serve(request -> json(200, "{}"));
        String expected = java.util.stream.IntStream.range(0, 2000).mapToObj(index -> "line-" + index + "\n").collect(java.util.stream.Collectors.joining());

        client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).contentType(MediaType.TEXT_PLAIN)
            .body(Flux.range(0, 2000).map(index -> "line-" + index + "\n"), String.class)
            .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));

        assertThat(new String(received.getFirst().body(), StandardCharsets.UTF_8)).isEqualTo(expected);
    }

    @Test
    void aRequestBodyInOneChunkAndOneWithoutAnyArriveWholeAndEmpty() {
        serve(request -> json(200, "{}"));
        byte[] body = new byte[300_000];
        for (int index = 0; index < body.length; index++) {
            body[index] = (byte) (index % 251);
        }

        client.post().uri(URI.create("plugin://workbuddy/wb-1/v1/x")).contentType(MediaType.APPLICATION_OCTET_STREAM).bodyValue(body)
            .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));
        client.get().uri(URI.create("plugin://workbuddy/wb-1/v1/y")).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));

        assertThat(received.get(0).body()).isEqualTo(body);
        assertThat(received.get(1).body()).isEmpty();
    }
}
