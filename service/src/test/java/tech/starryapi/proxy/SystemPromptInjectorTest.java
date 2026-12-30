package tech.starryapi.proxy;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class SystemPromptInjectorTest {
    private static final String CHAT = "/v1/chat/completions";
    private final ObjectMapper json = JsonMapper.builder().build();

    private PromptInjectionHub hub(PromptInjectionProvider... providers) {
        PromptInjectionHub hub = new PromptInjectionHub();
        for (PromptInjectionProvider provider : providers) {
            hub.register(provider);
        }
        return hub;
    }

    private SystemPromptInjector injector(PromptInjectionHub hub, int maxBytes) {
        return new SystemPromptInjector(hub, json, true, maxBytes);
    }

    private ObjectNode chat(String system, String user) {
        ObjectNode body = json.createObjectNode();
        body.put("model", "gpt-4o");
        ArrayNode messages = body.putArray("messages");
        if (system != null) {
            messages.addObject().put("role", "system").put("content", system);
        }
        messages.addObject().put("role", "user").put("content", user);
        return body;
    }

    /** system, user, assistant, user: two user turns, so that the first and the last one are different messages. */
    private ObjectNode conversation() {
        ObjectNode body = json.createObjectNode();
        body.put("model", "gpt-4o");
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", "客户端 system");
        messages.addObject().put("role", "user").put("content", "第一问");
        messages.addObject().put("role", "assistant").put("content", "第一答");
        messages.addObject().put("role", "user").put("content", "第二问");
        return body;
    }

    private static PromptInjectionProvider fixed(int order, String mode, String text) {
        return target -> List.of(new PromptInjectionSection(order, mode, text, "test"));
    }

    private static PromptInjectionProvider of(PromptInjectionSection... sections) {
        return target -> List.of(sections);
    }

    private static PromptInjectionSection at(int order, String place, String mode, String text) {
        return new PromptInjectionSection(order, mode, text, "s" + order, place, "");
    }

    private static String content(JsonNode request, int index) {
        return request.path("messages").path(index).path("content").asString("");
    }

    /** A provider that records what it was asked and what became of its sections. */
    private static final class Recorder implements PromptInjectionProvider {
        final List<PromptInjectionSection> answer;
        final List<PromptInjectionTarget> targets = new ArrayList<>();
        final List<List<PromptInjectionOutcome>> outcomes = new ArrayList<>();

        Recorder(PromptInjectionSection... answer) {
            this.answer = List.of(answer);
        }

        @Override public List<PromptInjectionSection> sections(PromptInjectionTarget target) {
            targets.add(target);
            return answer;
        }

        @Override public void outcomes(PromptInjectionTarget target, List<PromptInjectionOutcome> result) {
            outcomes.add(result);
        }
    }

    // ------------------------------------------------------------------------------------ the system prompt

    @Test
    void appendsToAnExistingSystemPrompt() {
        JsonNode injected = injector(hub(fixed(10, "after", "注入段")), 4096)
            .inject(chat("客户端 system", "你好"), "OPENAI_CHAT", CHAT, "key-1");

        assertEquals("客户端 system\n\n注入段", content(injected, 0));
        assertEquals(2, injected.path("messages").size());
    }

    @Test
    void insertsASystemMessageWhenTheClientSentNone() {
        JsonNode injected = injector(hub(fixed(10, "after", "注入段")), 4096)
            .inject(chat(null, "你好"), "OPENAI_CHAT", CHAT, "");

        assertEquals("system", injected.path("messages").path(0).path("role").asString(""));
        assertEquals("注入段", content(injected, 0));
        assertEquals("user", injected.path("messages").path(1).path("role").asString(""));
    }

    @Test
    void supportsBeforeReplaceAndOrdering() {
        JsonNode injected = injector(hub(fixed(20, "after", "后段"), fixed(10, "before", "前段")), 4096)
            .inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("前段\n\n原有\n\n后段", content(injected, 0));

        JsonNode replaced = injector(hub(fixed(10, "replace", "只留这段")), 4096)
            .inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");
        assertEquals("只留这段", content(replaced, 0));
    }

    @Test
    void aLaterSectionIsPlacedRelativeToWhatTheEarlierOnesLeft() {
        JsonNode injected = injector(hub(fixed(10, "replace", "新底"), fixed(20, "before", "头"), fixed(30, "after", "尾")), 4096)
            .inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("头\n\n新底\n\n尾", content(injected, 0));
    }

    @Test
    void systemPartsAreKeptAndTheInjectedTextBecomesTextParts() {
        ObjectNode body = json.createObjectNode();
        body.put("model", "claude-x");
        ArrayNode messages = body.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        ArrayNode parts = system.putArray("content");
        parts.addObject().put("type", "text").put("text", "第一段");
        ObjectNode cached = parts.addObject();
        cached.put("type", "text").put("text", "第二段");
        cached.putObject("cache_control").put("type", "ephemeral");
        messages.addObject().put("role", "user").put("content", "问题");

        JsonNode injected = injector(hub(fixed(10, "before", "前段"), fixed(20, "after", "后段")), 4096)
            .inject(body, "ANTHROPIC_MESSAGES", "/v1/messages", "");

        JsonNode merged = injected.path("messages").path(0).path("content");
        assertEquals(4, merged.size());
        assertEquals("前段", merged.get(0).path("text").asString(""));
        assertSame(parts.get(0), merged.get(1), "客户端自己的 part 原样保留");
        assertSame(parts.get(1), merged.get(2), "带 cache_control 的 part 原样保留");
        assertEquals("后段", merged.get(3).path("text").asString(""));
        assertEquals("text", merged.get(3).path("type").asString(""));

        JsonNode replaced = injector(hub(fixed(10, "replace", "只留这段")), 4096)
            .inject(body, "ANTHROPIC_MESSAGES", "/v1/messages", "");
        assertEquals("只留这段", content(replaced, 0), "替换后没有客户端的 part 可留，内容是字符串");
    }

    @Test
    void onlyTheFirstSystemMessageIsChangedAndADeveloperMessageIsNotTheSystemPrompt() {
        ObjectNode body = json.createObjectNode();
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "developer").put("content", "开发者指令");
        messages.addObject().put("role", "system").put("content", "系统一");
        messages.addObject().put("role", "system").put("content", "系统二");
        messages.addObject().put("role", "user").put("content", "问题");

        JsonNode injected = injector(hub(fixed(10, "after", "注入段")), 4096)
            .inject(body, "OPENAI_CHAT", CHAT, "");

        assertEquals("开发者指令", content(injected, 0));
        assertEquals("系统一\n\n注入段", content(injected, 1));
        assertEquals("系统二", content(injected, 2));

        ObjectNode onlyDeveloper = json.createObjectNode();
        ArrayNode only = onlyDeveloper.putArray("messages");
        only.addObject().put("role", "developer").put("content", "开发者指令");
        only.addObject().put("role", "user").put("content", "问题");
        JsonNode inserted = injector(hub(fixed(10, "after", "注入段")), 4096)
            .inject(onlyDeveloper, "OPENAI_CHAT", CHAT, "");
        assertEquals("system", inserted.path("messages").path(0).path("role").asString(""));
        assertEquals("开发者指令", content(inserted, 1));
    }

    // ------------------------------------------------------------------------------------ the user messages

    @Test
    void sectionsGoBeforeAndAfterTheFirstAndTheLastUserMessage() {
        JsonNode injected = injector(hub(of(
            at(10, "first-user", "before", "首前"),
            at(20, "first-user", "after", "首后"),
            at(30, "last-user", "before", "末前"),
            at(40, "last-user", "after", "末后"))), 4096)
            .inject(conversation(), "OPENAI_CHAT", CHAT, "");

        assertEquals("客户端 system", content(injected, 0), "用户位置的段落不会碰 system");
        assertEquals("首前\n\n第一问\n\n首后", content(injected, 1));
        assertEquals("第一答", content(injected, 2));
        assertEquals("末前\n\n第二问\n\n末后", content(injected, 3));
    }

    @Test
    void aConversationWithOneUserMessageGivesItToBothPlacesInOrder() {
        JsonNode injected = injector(hub(of(
            at(10, "first-user", "after", "甲"),
            at(20, "last-user", "after", "乙"),
            at(30, "last-user", "before", "丙"))), 4096)
            .inject(chat(null, "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("丙\n\n问题\n\n甲\n\n乙", content(injected, 0), "只有一条 system 之外的消息：它是第一条也是最后一条");
        assertEquals(1, injected.path("messages").size(), "只动用户位置时不会凭空插入 system 消息");
    }

    @Test
    void aUserMessageWithPartsKeepsEveryPartAndGetsTextPartsAround() {
        ObjectNode body = json.createObjectNode();
        ArrayNode messages = body.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode parts = user.putArray("content");
        parts.addObject().put("type", "text").put("text", "看图");
        parts.addObject().put("type", "image_url").putObject("image_url").put("url", "data:image/png;base64,AAAA");

        JsonNode injected = injector(hub(of(at(10, "last-user", "before", "前"), at(20, "last-user", "after", "后"))), 4096)
            .inject(body, "OPENAI_CHAT", CHAT, "");

        JsonNode merged = injected.path("messages").path(0).path("content");
        assertEquals(4, merged.size());
        assertEquals("前", merged.get(0).path("text").asString(""));
        assertSame(parts.get(0), merged.get(1));
        assertSame(parts.get(1), merged.get(2), "图片 part 不复制、不改动");
        assertEquals("后", merged.get(3).path("text").asString(""));
    }

    @Test
    void aUserMessageIsNeverReplaced() {
        Recorder recorder = new Recorder(at(10, "last-user", "replace", "不允许"));
        ObjectNode body = chat("原有", "问题");

        JsonNode injected = injector(hub(recorder), 4096).inject(body, "OPENAI_CHAT", CHAT, "");

        assertSame(body, injected);
        PromptInjectionOutcome outcome = recorder.outcomes.getFirst().getFirst();
        assertFalse(outcome.applied());
        assertEquals(PromptInjectionOutcome.REASON_UNSUPPORTED, outcome.reason());
    }

    @Test
    void aUserSectionOnARequestWithoutUserMessagesIsSkippedAndTheSystemOneStillGoesIn() {
        ObjectNode body = json.createObjectNode();
        body.putArray("messages").addObject().put("role", "system").put("content", "原有");
        Recorder recorder = new Recorder(at(10, "first-user", "after", "给用户"), at(20, "system", "after", "给系统"));

        JsonNode injected = injector(hub(recorder), 4096).inject(body, "OPENAI_CHAT", CHAT, "");

        assertEquals("原有\n\n给系统", content(injected, 0));
        List<PromptInjectionOutcome> outcomes = recorder.outcomes.getFirst();
        assertEquals(PromptInjectionOutcome.REASON_NO_USER, outcomes.get(0).reason());
        assertTrue(outcomes.get(1).applied());
    }

    // ------------------------------------------------------------------------------------ markers and budget

    @Test
    void aMarkerThatIsAlreadyThereKeepsTheSectionOut() {
        PromptInjectionSection guarded = new PromptInjectionSection(10, "after", "注入段", "g", "system", "【已注入】");
        Recorder recorder = new Recorder(guarded);

        ObjectNode body = chat("客户端写过【已注入】的话", "问题");
        assertSame(body, injector(hub(recorder), 4096).inject(body, "OPENAI_CHAT", CHAT, ""));
        assertEquals(PromptInjectionOutcome.REASON_PRESENT, recorder.outcomes.getFirst().getFirst().reason());

        JsonNode injected = injector(hub(of(guarded)), 4096).inject(chat("没写过", "问题"), "OPENAI_CHAT", CHAT, "");
        assertEquals("没写过\n\n注入段", content(injected, 0));
    }

    @Test
    void aMarkerAlsoSeesWhatAnEarlierSectionAdded() {
        PromptInjectionSection first = new PromptInjectionSection(10, "after", "甲【章】", "a", "system", "【章】");
        PromptInjectionSection second = new PromptInjectionSection(20, "after", "乙", "b", "system", "【章】");
        Recorder recorder = new Recorder(first, second);

        JsonNode injected = injector(hub(recorder), 4096).inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("原有\n\n甲【章】", content(injected, 0));
        assertTrue(recorder.outcomes.getFirst().get(0).applied());
        assertEquals(PromptInjectionOutcome.REASON_PRESENT, recorder.outcomes.getFirst().get(1).reason());
    }

    @Test
    void aMarkerOnAUserPlaceLooksAtThatMessageOnly() {
        PromptInjectionSection guarded = new PromptInjectionSection(10, "after", "补充", "g", "last-user", "补充");
        ObjectNode body = conversation();
        ((ObjectNode) body.path("messages").get(1)).put("content", "第一问里有补充二字");

        JsonNode injected = injector(hub(of(guarded)), 4096).inject(body, "OPENAI_CHAT", CHAT, "");

        assertEquals("第二问\n\n补充", content(injected, 3), "最后一条用户消息里没有，别的消息里有不算");
    }

    @Test
    void sectionsOverTheByteBudgetAreSkippedAndAllPlacesShareTheBudget() {
        Recorder recorder = new Recorder(at(10, "system", "after", "x".repeat(10)), at(20, "last-user", "after", "y".repeat(10)));

        JsonNode injected = injector(hub(recorder), 15).inject(chat(null, "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("x".repeat(10), content(injected, 0));
        assertEquals("问题", content(injected, 1));
        assertEquals(PromptInjectionOutcome.REASON_BUDGET, recorder.outcomes.getFirst().get(1).reason());

        ObjectNode untouched = chat(null, "问题");
        assertSame(untouched, injector(hub(fixed(10, "after", "x".repeat(64))), 16)
            .inject(untouched, "OPENAI_CHAT", CHAT, ""), "超预算时请求保持原样");
    }

    @Test
    void orderRunsAcrossPlacesAndBlankAndUnknownValuesFallBack() {
        Recorder recorder = new Recorder(
            at(30, "elsewhere", "sideways", "兜底到系统末尾"),
            at(10, "last-user", "before", "先"),
            at(20, "system", "after", "  "));

        JsonNode injected = injector(hub(recorder), 4096).inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("原有\n\n兜底到系统末尾", content(injected, 0), "不认识的位置按 system、不认识的模式按 after");
        assertEquals("先\n\n问题", content(injected, 1));
        List<PromptInjectionOutcome> outcomes = recorder.outcomes.getFirst();
        assertEquals(3, outcomes.size());
        assertTrue(outcomes.get(0).applied(), "回报按 provider 返回段落的顺序，不是应用顺序");
        assertEquals("先", outcomes.get(1).section().text());
        assertEquals(PromptInjectionOutcome.REASON_EMPTY, outcomes.get(2).reason());
    }

    // ------------------------------------------------------------------------------------ providers

    @Test
    void theProviderIsToldWhatItNeverSees() {
        Recorder recorder = new Recorder();
        ObjectNode body = chat("有 system", "问题");
        body.putArray("tools").addObject().put("type", "function");
        body.put("stream", true);

        injector(hub(recorder), 4096).inject(body, "GEMINI_GENERATE_CONTENT",
            "/v1beta/models/gemini-2.5-pro:generateContent", "key-9", "claude-cli/2.1\r\n(external)");

        PromptInjectionTarget target = recorder.targets.getFirst();
        assertEquals("gemini", target.protocol());
        assertEquals("gpt-4o", target.model());
        assertEquals("key-9", target.apiKeyId());
        assertTrue(target.streaming());
        assertTrue(target.hasTools());
        assertTrue(target.hasSystem());
        assertEquals("claude-cli/2.1  (external)", target.userAgent(), "控制字符换成空格");
        assertTrue(recorder.outcomes.isEmpty(), "provider 什么都没返回时不回调 outcomes");
    }

    @Test
    void targetFactsDefaultToUnknownAndAreCapped() {
        Recorder recorder = new Recorder();
        SystemPromptInjector injector = injector(hub(recorder), 4096);

        injector.inject(chat("   ", "问题"), "OPENAI_CHAT", CHAT, null);
        injector.inject(chat(null, "问题"), "OPENAI_CHAT", CHAT, "k", "u".repeat(500));

        PromptInjectionTarget blank = recorder.targets.get(0);
        assertEquals("", blank.apiKeyId());
        assertEquals("", blank.userAgent());
        assertFalse(blank.hasSystem(), "只有空白的 system 不算客户端有 system");
        assertFalse(blank.hasTools());
        assertEquals(200, recorder.targets.get(1).userAgent().length());

        PromptInjectionTarget legacy = new PromptInjectionTarget("openai", null, null, null, false);
        assertEquals("", legacy.model());
        assertFalse(legacy.hasTools());
        PromptInjectionSection oldSection = new PromptInjectionSection(1, "after", "x", "s");
        assertEquals("system", oldSection.place());
        assertEquals("", oldSection.skipIfContains());
    }

    @Test
    void aBrokenProviderDoesNotBreakTheRequest() {
        PromptInjectionProvider thrower = target -> {
            throw new IllegalStateException("boom");
        };
        PromptInjectionProvider linkage = target -> {
            throw new NoSuchMethodError("older host");
        };
        PromptInjectionProvider deaf = new PromptInjectionProvider() {
            @Override public List<PromptInjectionSection> sections(PromptInjectionTarget target) {
                return List.of(new PromptInjectionSection(10, "after", "仍然注入", "ok"));
            }

            @Override public void outcomes(PromptInjectionTarget target, List<PromptInjectionOutcome> outcomes) {
                throw new IllegalStateException("cannot take it");
            }
        };

        JsonNode injected = injector(hub(thrower, linkage, deaf), 4096).inject(chat(null, "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("仍然注入", content(injected, 0));
    }

    @Test
    void aSectionWithoutASourceIsHandledEvenWhenItIsSkipped() {
        Recorder recorder = new Recorder(new PromptInjectionSection(10, null, "x".repeat(64), null));
        ObjectNode body = chat("原有", "问题");

        JsonNode injected = injector(hub(recorder), 16).inject(body, "OPENAI_CHAT", CHAT, "");

        assertSame(body, injected);
        assertEquals(PromptInjectionOutcome.REASON_BUDGET, recorder.outcomes.getFirst().getFirst().reason());
    }

    @Test
    void anAbsurdModelOrPathIsLeftForValidationAndNoProviderIsAsked() {
        Recorder recorder = new Recorder(at(10, "system", "after", "x"));
        SystemPromptInjector injector = injector(hub(recorder), 4096);
        ObjectNode huge = chat("原有", "问题");
        huge.put("model", "m".repeat(5000));

        assertSame(huge, injector.inject(huge, "OPENAI_CHAT", CHAT, ""));
        ObjectNode body = chat("原有", "问题");
        assertSame(body, injector.inject(body, "OPENAI_CHAT", "/v1/" + "p".repeat(5000), ""));
        assertTrue(recorder.targets.isEmpty());
        assertNotSame(body, injector.inject(body, "OPENAI_CHAT", CHAT, ""), "an ordinary request is still injected");
    }

    @Test
    void aMarkerWithALineBreakIsSearchedInTheWholeTextAndOneWithoutIsSearchedPieceByPiece() {
        PromptInjectionSection multi = new PromptInjectionSection(10, "after", "甲", "m", "system", "第一行\n第二行");
        PromptInjectionSection single = new PromptInjectionSection(20, "after", "乙", "s", "system", "标记");
        Recorder recorder = new Recorder(multi, single);

        JsonNode injected = injector(hub(recorder), 4096)
            .inject(chat("开头 第一行\n第二行 结尾", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("开头 第一行\n第二行 结尾\n\n乙", content(injected, 0), "a marker with a line break is found in the system text");
        assertEquals(PromptInjectionOutcome.REASON_PRESENT, recorder.outcomes.getFirst().get(0).reason());
        assertTrue(recorder.outcomes.getFirst().get(1).applied());

        JsonNode again = injector(hub(of(single)), 4096).inject(chat("这里有标记二字", "问题"), "OPENAI_CHAT", CHAT, "");
        assertEquals("这里有标记二字", content(again, 0), "found in the client's text");
    }

    @Test
    void aReplaceTakesTheSectionsBeforeItAwayAndGivesTheirBytesBack() {
        PromptInjectionSection first = new PromptInjectionSection(10, "after", "甲甲甲", "a");
        PromptInjectionSection replace = new PromptInjectionSection(20, "replace", "乙", "b");
        PromptInjectionSection last = new PromptInjectionSection(30, "after", "丙", "c");
        Recorder recorder = new Recorder(first, replace, last);

        // 12 bytes: 甲甲甲 is 9, 乙 is 3 — without the refund 丙 would not fit after them.
        JsonNode injected = injector(hub(recorder), 12).inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("乙\n\n丙", content(injected, 0));
        List<PromptInjectionOutcome> outcomes = recorder.outcomes.getFirst();
        assertFalse(outcomes.get(0).applied());
        assertEquals(PromptInjectionOutcome.REASON_REPLACED, outcomes.get(0).reason(), "its text is not in the request");
        assertTrue(outcomes.get(1).applied());
        assertTrue(outcomes.get(2).applied(), "the bytes of the replaced section went back to the budget");

        PromptInjectionPreview.Result preview = injector(new PromptInjectionHub(), 4096).preview(
            new PromptInjectionTarget("openai", "m", "", CHAT, false), "原有", List.of(), List.of(first, replace));
        assertEquals("乙".getBytes(java.nio.charset.StandardCharsets.UTF_8).length, preview.injectedBytes());
        assertEquals(PromptInjectionOutcome.REASON_REPLACED, preview.outcomes().get(0).reason());
    }

    @Test
    void aSectionThatNamesNoSourceStillKeepsTheClientsPartsOnce() {
        ObjectNode body = json.createObjectNode();
        ArrayNode messages = body.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.putArray("content").addObject().put("type", "text").put("text", "客户端");
        messages.addObject().put("role", "user").put("content", "问题");

        JsonNode injected = injector(hub(of(new PromptInjectionSection(10, "before", "注入", ""))), 4096)
            .inject(body, "OPENAI_CHAT", CHAT, "");

        JsonNode parts = injected.path("messages").path(0).path("content");
        assertEquals(2, parts.size(), "the client's part is neither lost nor copied");
        assertEquals("注入", parts.get(0).path("text").asString(""));
        assertEquals("客户端", parts.get(1).path("text").asString(""));
    }

    @Test
    void aDeveloperMessageCountsAsInstructionsOfTheClientsOwn() {
        Recorder recorder = new Recorder();
        SystemPromptInjector injector = injector(hub(recorder), 4096);
        ObjectNode withDeveloper = json.createObjectNode();
        ArrayNode messages = withDeveloper.putArray("messages");
        messages.addObject().put("role", "developer").put("content", "开发者指令");
        messages.addObject().put("role", "user").put("content", "问题");
        ObjectNode blankDeveloper = json.createObjectNode();
        ArrayNode blank = blankDeveloper.putArray("messages");
        blank.addObject().put("role", "developer").put("content", "  ");
        blank.addObject().put("role", "user").put("content", "问题");

        injector.inject(withDeveloper, "OPENAI_CHAT", CHAT, "");
        injector.inject(blankDeveloper, "OPENAI_CHAT", CHAT, "");

        assertTrue(recorder.targets.get(0).hasSystem());
        assertFalse(recorder.targets.get(1).hasSystem());
    }

    @Test
    void nullSectionsAndNullListsAreIgnored() {
        PromptInjectionProvider nothing = target -> null;
        PromptInjectionProvider holes = target -> java.util.Arrays.asList(null, new PromptInjectionSection(10, "after", "有一段", "h"));

        JsonNode injected = injector(hub(nothing, holes), 4096).inject(chat(null, "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("有一段", content(injected, 0));
    }

    @Test
    void severalProvidersAreMergedInOrderAndEachIsToldAboutItsOwnSections() {
        Recorder one = new Recorder(at(20, "system", "after", "一号"));
        Recorder two = new Recorder(at(10, "system", "before", "二号"));

        JsonNode injected = injector(hub(one, two), 4096).inject(chat("原有", "问题"), "OPENAI_CHAT", CHAT, "");

        assertEquals("二号\n\n原有\n\n一号", content(injected, 0));
        assertEquals(1, one.outcomes.getFirst().size());
        assertEquals("一号", one.outcomes.getFirst().getFirst().section().text());
        assertEquals("二号", two.outcomes.getFirst().getFirst().section().text());
    }

    @Test
    void noProvidersLeavesTheSameInstance() {
        ObjectNode body = chat("原有", "问题");

        assertSame(body, injector(new PromptInjectionHub(), 4096).inject(body, "OPENAI_CHAT", CHAT, ""));
    }

    @Test
    void aSwitchedOffInjectorNeverAsksAProvider() {
        Recorder recorder = new Recorder(at(10, "system", "after", "x"));
        ObjectNode body = chat("原有", "问题");

        JsonNode injected = new SystemPromptInjector(hub(recorder), json, false, 4096).inject(body, "OPENAI_CHAT", CHAT, "");

        assertSame(body, injected);
        assertTrue(recorder.targets.isEmpty());
    }

    @Test
    void malformedMessagesAreLeftForValidationAndNoProviderIsAsked() {
        Recorder recorder = new Recorder(at(10, "system", "after", "注入段"));
        ObjectNode empty = json.createObjectNode();
        empty.put("model", "gpt-4o");
        empty.putArray("messages");
        ObjectNode missing = json.createObjectNode();
        ObjectNode notAnArray = json.createObjectNode();
        notAnArray.put("messages", "oops");

        SystemPromptInjector injector = injector(hub(recorder), 4096);
        assertSame(empty, injector.inject(empty, "OPENAI_CHAT", CHAT, ""));
        assertSame(missing, injector.inject(missing, "OPENAI_CHAT", CHAT, ""));
        assertSame(notAnArray, injector.inject(notAnArray, "OPENAI_CHAT", CHAT, ""));
        assertTrue(recorder.targets.isEmpty());
    }

    @Test
    void responsesModeIsNotInjected() {
        ObjectNode body = chat(null, "问题");

        JsonNode injected = injector(hub(fixed(10, "after", "注入段")), 4096)
            .inject(body, "OPENAI_RESPONSES", "/v1/responses", "");

        assertSame(body, injected);
    }

    // ------------------------------------------------------------------------------------ the request itself

    @Test
    void theClientsRequestIsNeverChangedAndWhatDidNotChangeIsShared() {
        ObjectNode body = conversation();
        ObjectNode tools = body.putObject("metadata");
        tools.put("k", "v");
        JsonNode snapshot = body.deepCopy();

        JsonNode injected = injector(hub(of(at(10, "last-user", "after", "末后"), at(20, "system", "after", "尾"))), 4096)
            .inject(body, "OPENAI_CHAT", CHAT, "");

        assertEquals(snapshot, body, "原请求一个字都没变");
        assertNotSame(body, injected);
        assertSame(body.get("metadata"), injected.get("metadata"), "顶层字段共享，不整棵复制");
        assertSame(body.path("messages").get(1), injected.path("messages").get(1), "没改的消息共享");
        assertSame(body.path("messages").get(2), injected.path("messages").get(2));
        assertNotSame(body.path("messages").get(0), injected.path("messages").get(0));
        assertNotSame(body.path("messages").get(3), injected.path("messages").get(3));
    }

    // ------------------------------------------------------------------------------------ preview

    @Test
    void thePreviewRunsTheSameMergeOverASampleConversation() {
        SystemPromptInjector injector = injector(new PromptInjectionHub(), 4096);
        PromptInjectionTarget target = new PromptInjectionTarget("openai", "gpt-4o", "", CHAT, false);

        PromptInjectionPreview.Result result = injector.preview(target, "客户端 system", List.of("问题"), List.of(
            new PromptInjectionSection(10, "before", "前段", "a"),
            new PromptInjectionSection(20, "after", "后段", "b", "last-user", ""),
            new PromptInjectionSection(30, "after", "越界", "c", "system", "客户端")));

        assertEquals(List.of(new PromptInjectionPreview.Segment("a", "前段"), new PromptInjectionPreview.Segment("", "客户端 system")),
            result.system());
        assertEquals(List.of(List.of(new PromptInjectionPreview.Segment("", "问题"), new PromptInjectionPreview.Segment("b", "后段"))),
            result.users());
        assertEquals(3, result.outcomes().size());
        assertTrue(result.outcomes().get(0).applied());
        assertEquals(PromptInjectionOutcome.REASON_PRESENT, result.outcomes().get(2).reason());
        assertEquals("前段".getBytes(java.nio.charset.StandardCharsets.UTF_8).length
            + "后段".getBytes(java.nio.charset.StandardCharsets.UTF_8).length, result.injectedBytes());
        assertTrue(injector.enabled());
        assertEquals(4096, injector.maxBytes());
    }

    @Test
    void thePreviewDropsABlankClientSystemAndHonoursReplaceAndMissingUsers() {
        SystemPromptInjector injector = injector(new PromptInjectionHub(), 4096);
        PromptInjectionTarget target = new PromptInjectionTarget("anthropic", "claude-x", "", "/v1/messages", true);

        PromptInjectionPreview.Result bare = injector.preview(target, null, List.of(), List.of(
            new PromptInjectionSection(10, "after", "系统段", "a"),
            new PromptInjectionSection(20, "after", "用户段", "b", "first-user", "")));
        assertEquals(List.of(new PromptInjectionPreview.Segment("a", "系统段")), bare.system());
        assertTrue(bare.users().isEmpty());
        assertEquals(PromptInjectionOutcome.REASON_NO_USER, bare.outcomes().get(1).reason());

        PromptInjectionPreview.Result replaced = injector.preview(target, "会被替换", List.of("问"), List.of(
            new PromptInjectionSection(10, "replace", "新的", "r")));
        assertEquals(List.of(new PromptInjectionPreview.Segment("r", "新的")), replaced.system());
    }

    @Test
    void thePreviewAcceptsNullArguments() {
        PromptInjectionPreview.Result result = injector(new PromptInjectionHub(), 4096)
            .preview(new PromptInjectionTarget("openai", "m", "", CHAT, false), null, null, null);

        assertTrue(result.system().isEmpty());
        assertTrue(result.users().isEmpty());
        assertEquals(0, result.injectedBytes());
    }

    // ------------------------------------------------------------------------------------ the registry

    @Test
    void theRegistrySnapshotIsStableWhenAProviderUnregisters() {
        PromptInjectionHub hub = new PromptInjectionHub();
        PromptInjectionProvider provider = fixed(10, "after", "注入段");
        hub.register(provider);
        assertEquals(List.of(provider), hub.providers());

        hub.unregister(provider);

        assertTrue(hub.providers().isEmpty());
    }

    @Test
    void revokingAnOwnerDropsOnlyThatPluginsProviders() {
        PromptInjectionHub hub = new PromptInjectionHub();
        PromptInjectionProvider mine = fixed(10, "after", "我的");
        PromptInjectionProvider other = fixed(20, "after", "别人的");
        hub.register("prompt-inject", mine);
        hub.register("some-other-plugin", other);

        hub.revoke("prompt-inject");

        assertEquals(List.of(other), hub.providers());
    }
}
