package tech.starryapi.proxy;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What {@link SystemPromptInjector.Injected#relay} does: the text that was decided for a request is put into the Chat body
 * made for a relay of the same conversation, a body of another shape (the sanitized and canonical one a relay is sent, built
 * of the original request and not of the chat shape the injection was made into). The decisions are not made again, so what
 * is looked at here is that the relay is given the text the request was, in the places of its own history, and that the
 * providers are neither asked nor told twice.
 */
class SystemPromptInjectorRelayTest {
    private static final String MESSAGES = "/v1/messages";
    private final ObjectMapper json = JsonMapper.builder().build();

    private SystemPromptInjector injector(int maxBytes, PromptInjectionProvider... providers) {
        PromptInjectionHub hub = new PromptInjectionHub();
        for (PromptInjectionProvider provider : providers) {
            hub.register(provider);
        }
        return new SystemPromptInjector(hub, json, true, maxBytes);
    }

    private static PromptInjectionSection at(int order, String place, String mode, String text) {
        return new PromptInjectionSection(order, mode, text, "s" + order, place, "");
    }

    private static PromptInjectionProvider of(PromptInjectionSection... sections) {
        return target -> List.of(sections);
    }

    /** A provider that records what it was asked and what became of its sections. */
    private static final class Recorder implements PromptInjectionProvider {
        final List<PromptInjectionSection> answer;
        final List<PromptInjectionTarget> targets = new ArrayList<>();
        final List<List<PromptInjectionOutcome>> outcomes = new ArrayList<>();

        Recorder(PromptInjectionSection... answer) {
            this.answer = List.of(answer);
        }

        @Override public synchronized List<PromptInjectionSection> sections(PromptInjectionTarget target) {
            targets.add(target);
            return answer;
        }

        @Override public synchronized void outcomes(PromptInjectionTarget target, List<PromptInjectionOutcome> result) {
            outcomes.add(result);
        }
    }

    /** The chat shape the injection is made into: the system prompt, then the turns. */
    private ObjectNode chat(String system, String... turns) {
        ObjectNode body = json.createObjectNode();
        body.put("model", "claude-sonnet-4.5");
        ArrayNode messages = body.putArray("messages");
        if (system != null) {
            messages.addObject().put("role", "system").put("content", system);
        }
        for (int index = 0; index < turns.length; index++) {
            messages.addObject().put("role", index % 2 == 0 ? "user" : "assistant").put("content", turns[index]);
        }
        return body;
    }

    /** The body a relay is sent: no model, the messages as the sanitizer and the canonicalizer leave them. */
    private ObjectNode relayBody(String system, String... turns) {
        ObjectNode body = chat(system, turns);
        body.remove("model");
        body.put("max_tokens", 4096);
        body.put("stream", false);
        return body;
    }

    private static String content(JsonNode body, int index) {
        return body.path("messages").path(index).path("content").asString("");
    }

    private SystemPromptInjector.Injected injected(PromptInjectionProvider provider, JsonNode request) {
        return injector(65_536, provider).injectFor(request, "ANTHROPIC_MESSAGES", MESSAGES, "key-1", "claude-cli/2.1");
    }

    // ------------------------------------------------------------------------------------ nothing to give a relay

    @Test
    void aRequestNothingWasAddedToHasNoRelayInjectionAndIsTheSameInstance() {
        ObjectNode body = chat("系统", "问题");

        SystemPromptInjector.Injected none = injector(65_536).injectFor(body, "ANTHROPIC_MESSAGES", MESSAGES, "key-1", "");
        assertSame(body, none.request());
        assertNull(none.relay(), "no provider");

        SystemPromptInjector.Injected silent = injected(of(), body);
        assertSame(body, silent.request());
        assertNull(silent.relay(), "a provider that adds nothing");

        PromptInjectionSection tooBig = at(10, "system", "after", "x".repeat(64));
        SystemPromptInjector.Injected refused = injector(16, of(tooBig)).injectFor(body, "ANTHROPIC_MESSAGES", MESSAGES, "", "");
        assertSame(body, refused.request());
        assertNull(refused.relay(), "every section was skipped");

        SystemPromptInjector.Injected off = new SystemPromptInjector(new PromptInjectionHub(), json, false, 4096)
            .injectFor(body, "ANTHROPIC_MESSAGES", MESSAGES, "", "");
        assertSame(body, off.request());
        assertNull(off.relay(), "switched off");

        PromptInjectionHub hub = new PromptInjectionHub();
        hub.register(of(at(10, "system", "after", "注入")));
        SystemPromptInjector.Injected responses = new SystemPromptInjector(hub, json, true, 4096)
            .injectFor(body, "OPENAI_RESPONSES", "/v1/responses", "", "");
        assertSame(body, responses.request());
        assertNull(responses.relay(), "the Responses endpoint is not injected");
    }

    @Test
    void injectIsTheRequestOfInjectFor() {
        PromptInjectionProvider provider = of(at(10, "system", "after", "注入"), at(20, "last-user", "before", "前"));
        ObjectNode body = chat("系统", "问题");

        assertEquals(injected(provider, body).request(),
            injector(65_536, provider).inject(body, "ANTHROPIC_MESSAGES", MESSAGES, "key-1", "claude-cli/2.1"));
    }

    // ------------------------------------------------------------------------------------ the same text

    @Test
    void aBodyOfTheShapeOfTheRequestIsGivenExactlyWhatTheRequestWas() {
        List<List<PromptInjectionSection>> cases = List.of(
            List.of(at(10, "system", "before", "前"), at(20, "system", "after", "后")),
            List.of(at(10, "system", "after", "甲"), at(20, "system", "replace", "新底"), at(30, "system", "before", "头"),
                at(40, "system", "after", "尾")),
            List.of(at(10, "first-user", "before", "首前"), at(20, "first-user", "after", "首后"),
                at(30, "last-user", "before", "末前"), at(40, "last-user", "after", "末后")),
            List.of(at(10, "system", "after", "系"), at(20, "first-user", "after", "首"), at(30, "last-user", "after", "末")),
            List.of(at(40, "last-user", "after", "丁"), at(10, "last-user", "before", "甲"), at(20, "first-user", "before", "乙"),
                at(30, "system", "replace", "丙")));
        List<ObjectNode> conversations = List.of(
            chat("系统", "只有一问"),
            chat(null, "只有一问"),
            chat("系统", "第一问", "第一答", "第二问"),
            chat(null, "第一问", "第一答", "第二问", "第二答", "第三问"));

        for (List<PromptInjectionSection> sections : cases) {
            for (ObjectNode conversation : conversations) {
                SystemPromptInjector.Injected result = injected(of(sections.toArray(PromptInjectionSection[]::new)), conversation);

                ObjectNode relay = conversation.deepCopy();
                relay.remove("model");
                ObjectNode expected = (ObjectNode) result.request().deepCopy();
                expected.remove("model");
                assertEquals(expected, result.relay().apply(relay), sections + " on " + conversation);
            }
        }
    }

    @Test
    void theSystemPromptOfARelayBodyKeepsItsPartsAndTheirCacheControls() {
        PromptInjectionProvider provider = of(at(10, "system", "before", "前段"), at(20, "system", "after", "后段"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "问题"));
        ObjectNode relay = relayBody(null, "问题");
        ObjectNode system = ((ArrayNode) relay.path("messages")).insertObject(0);
        system.put("role", "system");
        ArrayNode parts = system.putArray("content");
        parts.addObject().put("type", "text").put("text", "第一段");
        ObjectNode cached = parts.addObject();
        cached.put("type", "text").put("text", "第二段");
        cached.putObject("cache_control").put("type", "ephemeral").put("ttl", "1h");

        ObjectNode sent = result.relay().apply(relay);

        JsonNode merged = sent.path("messages").path(0).path("content");
        assertEquals(4, merged.size());
        assertEquals("前段", merged.get(0).path("text").asString(""));
        assertSame(parts.get(0), merged.get(1), "the part the client sent is not copied");
        assertSame(parts.get(1), merged.get(2), "nor the one with the cache control");
        assertEquals("后段", merged.get(3).path("text").asString(""));
        assertEquals("text", merged.get(3).path("type").asString(""));
        assertFalse(merged.get(0).has("cache_control"));
        assertFalse(merged.get(3).has("cache_control"));
    }

    @Test
    void aRelayBodyWithoutASystemPromptIsGivenOneAtTheFront() {
        // The client's only system block was the billing header of Claude Code, which the sanitizer left out of the body of a relay.
        PromptInjectionProvider provider = of(at(10, "system", "after", "注入"));
        SystemPromptInjector.Injected result = injected(provider, chat("x-anthropic-billing-header: cc_version=1;", "问题"));

        ObjectNode sent = result.relay().apply(relayBody(null, "问题"));

        assertEquals(2, sent.path("messages").size());
        assertEquals("system", sent.path("messages").path(0).path("role").asString(""));
        assertEquals("注入", content(sent, 0));
        assertEquals("问题", content(sent, 1));
    }

    @Test
    void aReplaceTakesTheSystemPromptOfTheRelayBodyToo() {
        PromptInjectionProvider provider = of(at(10, "system", "after", "会被取代"), at(20, "system", "replace", "新底"),
            at(30, "system", "before", "头"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "问题"));

        ObjectNode sent = result.relay().apply(relayBody("系统（中转版）", "问题"));

        assertEquals("头\n\n新底", content(sent, 0), "the sections a replace took away are not in the body of the relay either");
        assertEquals("问题", content(sent, 1));
    }

    // ------------------------------------------------------------------------------------ the history of the relay

    @Test
    void userSectionsGoOnTheFirstAndLastUserMessageOfTheHistoryTheRelayIsSent() {
        PromptInjectionProvider provider = of(at(10, "first-user", "before", "首前"), at(20, "last-user", "after", "末后"));
        // Two turns of the user that follow each other are two messages in the chat shape the injection was made into...
        ObjectNode request = chat("系统", "甲");
        ((ArrayNode) request.path("messages")).addObject().put("role", "user").put("content", "乙");

        SystemPromptInjector.Injected result = injected(provider, request);

        assertEquals(3, result.request().path("messages").size());
        assertEquals("首前\n\n甲", content(result.request(), 1));
        assertEquals("乙\n\n末后", content(result.request(), 2));
        // ...and one message in the history of a relay, where the canonicalizer joined them: the first and the last user
        // message are the same one, and it is given both sections.
        ObjectNode relay = relayBody("系统", "甲\n\n乙");

        ObjectNode sent = result.relay().apply(relay);

        assertEquals(2, sent.path("messages").size());
        assertEquals("首前\n\n甲\n\n乙\n\n末后", content(sent, 1));
    }

    @Test
    void aToolResultTheCanonicalizerMadeTextOfIsTheLastUserMessageOfTheHistoryTheRelayIsSent() {
        PromptInjectionProvider provider = of(at(10, "last-user", "after", "末后"));
        // In the chat shape the tool result is a tool message and the only user message is the question.
        ObjectNode request = chat("系统", "问题");
        ((ArrayNode) request.path("messages")).addObject().put("role", "assistant").put("content", "好");
        ((ArrayNode) request.path("messages")).addObject().put("role", "tool").put("tool_call_id", "c1").put("content", "结果");
        SystemPromptInjector.Injected result = injected(provider, request);
        assertEquals("问题\n\n末后", content(result.request(), 1));

        // A history without tools that tells the calls as text makes a user message of the result: that is what the relay is sent last.
        ObjectNode relay = relayBody("系统", "问题", "好");
        ((ArrayNode) relay.path("messages")).addObject().put("role", "user").put("content", "Tool result:\n结果");

        ObjectNode sent = result.relay().apply(relay);

        assertEquals("问题", content(sent, 1));
        assertEquals("Tool result:\n结果\n\n末后", content(sent, 3));
    }

    @Test
    void aUserMessageWithPartsKeepsEveryPartAndGetsTextPartsAround() {
        PromptInjectionProvider provider = of(at(10, "last-user", "before", "前"), at(20, "last-user", "after", "后"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "看图"));
        ObjectNode relay = relayBody("系统");
        ObjectNode user = ((ArrayNode) relay.path("messages")).addObject();
        user.put("role", "user");
        ArrayNode parts = user.putArray("content");
        parts.addObject().put("type", "text").put("text", "看图");
        parts.addObject().put("type", "image_url").putObject("image_url").put("url", "data:image/png;base64,AAAA");

        ObjectNode sent = result.relay().apply(relay);

        JsonNode merged = sent.path("messages").path(1).path("content");
        assertEquals(4, merged.size());
        assertEquals("前", merged.get(0).path("text").asString(""));
        assertSame(parts.get(0), merged.get(1));
        assertSame(parts.get(1), merged.get(2), "the image is neither copied nor changed");
        assertEquals("后", merged.get(3).path("text").asString(""));
    }

    @Test
    void aRelayBodyWithNoUserMessageTakesTheSystemSectionsAndSkipsTheOthers() {
        PromptInjectionProvider provider = of(at(10, "system", "after", "给系统"), at(20, "first-user", "after", "给用户"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "问题"));
        ObjectNode relay = relayBody("系统");

        ObjectNode sent = result.relay().apply(relay);

        assertEquals(1, sent.path("messages").size());
        assertEquals("系统\n\n给系统", content(sent, 0));
    }

    @Test
    void aUserSectionOnlyBodyThatHasNoUserMessageIsReturnedAsItIs() {
        PromptInjectionProvider provider = of(at(10, "last-user", "after", "给用户"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "问题"));
        ObjectNode relay = relayBody("系统");

        assertSame(relay, result.relay().apply(relay));
    }

    // ------------------------------------------------------------------------------------ decided once

    @Test
    void whatWasDecidedForTheRequestIsNotDecidedAgainForTheBodyOfTheRelay() {
        PromptInjectionSection guarded = new PromptInjectionSection(10, "after", "守卫段", "g", "system", "【章】");
        PromptInjectionSection plain = at(20, "system", "after", "普通段");
        // The request carries the marker, so the guarded section was skipped for it; the system prompt of the body of the relay
        // does not (the client's text was cut differently), and the section is still not put into it.
        SystemPromptInjector.Injected result = injected(of(guarded, plain), chat("客户端写过【章】", "问题"));
        assertEquals("客户端写过【章】\n\n普通段", content(result.request(), 0));

        ObjectNode sent = result.relay().apply(relayBody("客户端", "问题"));

        assertEquals("客户端\n\n普通段", content(sent, 0));
    }

    @Test
    void theByteBudgetIsTheRequestsAndTheRelayIsGivenWhatFitted() {
        Recorder recorder = new Recorder(at(10, "system", "after", "x".repeat(10)), at(20, "system", "after", "y".repeat(10)));
        SystemPromptInjector.Injected result = injector(15, recorder)
            .injectFor(chat("系统", "问题"), "ANTHROPIC_MESSAGES", MESSAGES, "", "");
        assertEquals("系统\n\n" + "x".repeat(10), content(result.request(), 0));

        ObjectNode sent = result.relay().apply(relayBody("系统", "问题"));

        assertEquals("系统\n\n" + "x".repeat(10), content(sent, 0));
        assertEquals(PromptInjectionOutcome.REASON_BUDGET, recorder.outcomes.getFirst().get(1).reason());
    }

    @Test
    void theProvidersAreAskedAndToldOnceHoweverManyBodiesTheRelayIsGiven() {
        Recorder recorder = new Recorder(at(10, "system", "after", "注入"), at(20, "last-user", "after", "提醒"));
        SystemPromptInjector.Injected result = injector(65_536, recorder)
            .injectFor(chat("系统", "问题"), "ANTHROPIC_MESSAGES", MESSAGES, "key-1", "claude-cli/2.1");

        for (int body = 0; body < 5; body++) {
            result.relay().apply(relayBody("系统", "问题"));
        }

        assertEquals(1, recorder.targets.size());
        assertEquals(1, recorder.outcomes.size());
        assertEquals(List.of(true, true), recorder.outcomes.getFirst().stream().map(PromptInjectionOutcome::applied).toList());
        PromptInjectionTarget target = recorder.targets.getFirst();
        assertEquals("anthropic", target.protocol());
        assertEquals(MESSAGES, target.path());
        assertEquals("key-1", target.apiKeyId());
        assertEquals("claude-cli/2.1", target.userAgent());
    }

    // ------------------------------------------------------------------------------------ the body

    @Test
    void theBodyThatIsGivenIsNeverEditedAndWhatDidNotChangeIsShared() {
        PromptInjectionProvider provider = of(at(10, "system", "after", "注入"), at(20, "last-user", "after", "提醒"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "一问", "一答", "二问"));
        ObjectNode relay = relayBody("系统", "一问", "一答", "二问");
        relay.putArray("tools").addObject().put("type", "function");
        JsonNode snapshot = relay.deepCopy();

        ObjectNode sent = result.relay().apply(relay);

        assertEquals(snapshot, relay, "the body the sanitizer made is not edited");
        assertNotSame(relay, sent);
        assertSame(relay.get("tools"), sent.get("tools"), "the fields of the body are shared");
        assertSame(relay.path("messages").get(1), sent.path("messages").get(1), "so are the messages that did not change");
        assertSame(relay.path("messages").get(2), sent.path("messages").get(2));
        assertNotSame(relay.path("messages").get(0), sent.path("messages").get(0));
        assertNotSame(relay.path("messages").get(3), sent.path("messages").get(3));
        assertEquals("系统\n\n注入", content(sent, 0));
        assertEquals("二问\n\n提醒", content(sent, 3));
    }

    @Test
    void aBodyTheTextCannotBePutIntoIsReturnedAsItIs() {
        SystemPromptInjector.Injected result = injected(of(at(10, "system", "after", "注入")), chat("系统", "问题"));
        ObjectNode missing = json.createObjectNode();
        ObjectNode empty = json.createObjectNode();
        empty.putArray("messages");
        ObjectNode notAnArray = json.createObjectNode();
        notAnArray.put("messages", "oops");

        assertSame(missing, result.relay().apply(missing));
        assertSame(empty, result.relay().apply(empty));
        assertSame(notAnArray, result.relay().apply(notAnArray));
    }

    @Test
    void theRelayInjectionIsSafeToUseFromSeveralThreadsAtOnce() throws Exception {
        PromptInjectionProvider provider = of(at(10, "system", "before", "头"), at(20, "system", "after", "尾"),
            at(30, "first-user", "before", "首"), at(40, "last-user", "after", "末"));
        SystemPromptInjector.Injected result = injected(provider, chat("系统", "一问", "一答", "二问"));
        UnaryOperator<ObjectNode> relay = result.relay();
        ObjectNode shared = relayBody("系统", "一问", "一答", "二问");
        JsonNode expected = relay.apply(shared);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> runs = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                Callable<Boolean> run = () -> {
                    for (int round = 0; round < 200; round++) {
                        if (!expected.equals(relay.apply(shared))) {
                            return false;
                        }
                    }
                    return true;
                };
                runs.add(pool.submit(run));
            }
            for (Future<Boolean> run : runs) {
                assertTrue(run.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals("头\n\n系统\n\n尾", content(expected, 0));
        assertEquals("首\n\n一问", content(expected, 1));
        assertEquals("二问\n\n末", content(expected, 3));
    }

    @Test
    void theSectionsAReplaceTookAwayStayOutOfTheRelayBodyAndTheOnesTheirBytesMadeRoomForAreIn() {
        // 12 bytes: 甲甲甲 (9) fits; 乙 (3) replaces it and gives the 9 back, so 丙丙丙 (9) fits too, as it does for the request.
        Recorder recorder = new Recorder(
            at(10, "system", "after", "甲甲甲"),
            at(20, "system", "replace", "乙"),
            at(30, "system", "after", "丙丙丙"));
        SystemPromptInjector.Injected result = injector(12, recorder)
            .injectFor(chat("系统", "问题"), "ANTHROPIC_MESSAGES", MESSAGES, "", "");
        assertEquals("乙\n\n丙丙丙", content(result.request(), 0));

        ObjectNode sent = result.relay().apply(relayBody("系统（中转版）", "问题"));

        assertEquals("乙\n\n丙丙丙", content(sent, 0));
        assertFalse(sent.toString().contains("甲甲甲"), "the section the replace took away is not put back");
        assertFalse(sent.toString().contains("系统（中转版）"), "nor is the system prompt that was replaced");
        List<PromptInjectionOutcome> outcomes = recorder.outcomes.getFirst();
        assertEquals(PromptInjectionOutcome.REASON_REPLACED, outcomes.get(0).reason());
        assertTrue(outcomes.get(1).applied());
        assertTrue(outcomes.get(2).applied());
        assertEquals(1, recorder.outcomes.size(), "and the provider is told once");
    }

    @Test
    void aProviderRevokedWhileItIsToldStillHasItsDecidedSectionsInTheRelayBodyAndIsNotAskedAgain() {
        PromptInjectionHub hub = new PromptInjectionHub();
        List<PromptInjectionTarget> asked = new ArrayList<>();
        hub.register(new PromptInjectionProvider() {
            @Override public List<PromptInjectionSection> sections(PromptInjectionTarget target) {
                asked.add(target);
                return List.of(at(10, "system", "after", "注入"));
            }

            @Override public void outcomes(PromptInjectionTarget target, List<PromptInjectionOutcome> result) {
                hub.unregister(this);
            }
        });
        SystemPromptInjector.Injected result = new SystemPromptInjector(hub, json, true, 4096)
            .injectFor(chat("系统", "问题"), "ANTHROPIC_MESSAGES", MESSAGES, "k", "");
        assertTrue(hub.providers().isEmpty(), "the plugin is gone by the time the relay body is made");

        ObjectNode sent = result.relay().apply(relayBody("系统", "问题"));

        assertEquals("系统\n\n注入", content(sent, 0), "what was decided for the request is what the relay is sent");
        assertEquals(1, asked.size(), "and the provider, which is gone, is not asked again");
    }

    @Test
    void aBodyTheMergeFailsOnIsReturnedAsItIsAndTheFailureIsNotAnError() {
        SystemPromptInjector.Injected result = injected(of(at(10, "system", "after", "注入")), chat("系统", "问题"));
        ObjectNode exploding = spy(relayBody("系统", "问题"));
        doThrow(new IllegalStateException("boom")).when(exploding).get("messages");

        ObjectNode sent = result.relay().apply(exploding);

        assertSame(exploding, sent, "the relay is sent the body without the text, and the request goes on");
    }

    @Test
    void theRelayInjectionKeepsNeitherTheRequestNorItsMergedCopyAlive() throws InterruptedException {
        List<WeakReference<Object>> references = new ArrayList<>();

        UnaryOperator<ObjectNode> relay = relayOfARequestThatIsLetGo(references);

        boolean collected = false;
        for (int attempt = 0; attempt < 100 && !collected; attempt++) {
            System.gc();
            collected = references.stream().allMatch(reference -> reference.get() == null);
            if (!collected) {
                Thread.sleep(20);
            }
        }
        assertTrue(collected, "a relay body is made minutes after the request came in: the closure holds the decided text, not the request");
        assertEquals("系统\n\n注入", content(relay.apply(relayBody("系统", "问题")), 0), "and it still works");
    }

    /** Builds the request and its injection in a frame of its own, so that only the relay injection outlives it. */
    private UnaryOperator<ObjectNode> relayOfARequestThatIsLetGo(List<WeakReference<Object>> references) {
        ObjectNode request = chat("系统", "问题");
        SystemPromptInjector.Injected injected = injected(of(at(10, "system", "after", "注入")), request);
        references.add(new WeakReference<>(request));
        references.add(new WeakReference<>(injected.request()));
        return injected.relay();
    }
}
