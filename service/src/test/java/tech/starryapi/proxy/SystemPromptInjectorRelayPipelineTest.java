package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.platform.anthropic.AnthropicRequestAdapter;
import tech.starryapi.platform.xproto.AnthropicChatWireConverter;
import tech.starryapi.platform.xproto.ChatCanonicalizer;
import tech.starryapi.platform.xproto.ChatWireSanitizer;
import tech.starryapi.platform.xproto.ChatWireSanitizer.Settings;
import tech.starryapi.platform.xproto.ChatWireSanitizer.Wire;
import tech.starryapi.platform.xproto.GeminiChatConverter;
import tech.starryapi.platform.xproto.StrictChatLint;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The text plugins add, put into the bodies that the real pipeline of the relays makes of realistic requests: the converter,
 * the sanitizer and the canonicalizer, for members that pass cache control through or not, see images or not, and whose
 * upstream needs tools for a tool history or not. The injection comes last ({@code XpEligibility.build}), so what is looked at
 * is that the body that is sent still passes the lint, that the canonicalizer would not change it (the canonical form is a
 * fixed point, as it is without the injection) and that every section is in it once.
 */
class SystemPromptInjectorRelayPipelineTest {

    private static final String BEFORE = "[BEFORE-SYSTEM]";
    private static final String AFTER = "[AFTER-SYSTEM]";
    private static final String FIRST = "[BEFORE-FIRST-USER]";
    private static final String LAST = "[AFTER-LAST-USER]";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final AnthropicRequestAdapter native_ = new AnthropicRequestAdapter(json, new DefaultModelCatalogProvider());
    private final AnthropicChatWireConverter relayConverter = new AnthropicChatWireConverter(json);
    private final GeminiChatConverter geminiConverter = new GeminiChatConverter(json);

    private SystemPromptInjector.Injected injected(JsonNode nativeChat, String mode, String path) {
        PromptInjectionHub hub = new PromptInjectionHub();
        hub.register(target -> List.of(
            new PromptInjectionSection(10, "before", BEFORE, "b", "system", ""),
            new PromptInjectionSection(20, "after", AFTER, "a", "system", ""),
            new PromptInjectionSection(30, "before", FIRST, "f", "first-user", ""),
            new PromptInjectionSection(40, "after", LAST, "l", "last-user", "")));
        return new SystemPromptInjector(hub, json, true, 65_536).injectFor(nativeChat, mode, path, "key-1", "ua");
    }

    private static List<Settings> members() {
        List<Settings> members = new ArrayList<>();
        for (boolean vision : new boolean[] {false, true}) {
            for (boolean cache : new boolean[] {false, true}) {
                for (boolean toolsForHistory : new boolean[] {false, true}) {
                    members.add(new Settings(vision, false, false, cache, true, false, false, false, false, toolsForHistory));
                }
            }
        }
        return members;
    }

    private JsonNode read(String text) {
        return json.readTree(text);
    }

    private List<String> messagesRequests() {
        String tool = "\"tools\":[{\"name\":\"Bash\",\"description\":\"Runs a command\",\"input_schema\":{\"type\":\"object\","
            + "\"properties\":{\"command\":{\"type\":\"string\"}}}}]";
        String image = "{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"iVBORw0KGgo=\"}}";
        return List.of(
            // Claude Code, first turn: the billing header and a cached system block, cached user blocks, tools.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096," + tool + ",\"system\":["
                + "{\"type\":\"text\",\"text\":\"x-anthropic-billing-header: cc_version=2.1.0; cch=abc123;\"},"
                + "{\"type\":\"text\",\"text\":\"You are Claude Code\",\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"<reminder>be brief</reminder>\"},"
                + "{\"type\":\"text\",\"text\":\"list the files\",\"cache_control\":{\"type\":\"ephemeral\"}}]}]}",
            // A tool round trip, the result of the tool a user turn of its own.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096," + tool + ",\"system\":\"You are a careful assistant\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"list the files\"},"
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"Looking.\"},{\"type\":\"tool_use\","
                + "\"id\":\"toolu_01\",\"name\":\"Bash\",\"input\":{\"command\":\"ls\"}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_01\",\"content\":\"a.c\\nb.c\"},"
                + "{\"type\":\"text\",\"text\":\"now count them\"}]}]}",
            // The same history sent to summarize it, the tools taken out.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096,\"system\":\"Summarize the conversation\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"list the files\"},"
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_01\",\"name\":\"Bash\","
                + "\"input\":{\"command\":\"ls\"}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_01\",\"content\":\"a.c\"}]}]}",
            // An image in the turn of the user, and a tool result that failed with an image of its own.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096," + tool + ",\"messages\":["
                + "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"what is this\"}," + image + "]},"
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_02\",\"name\":\"Bash\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_02\",\"is_error\":true,"
                + "\"content\":[" + image + "]}]}]}",
            // Turns of the user that follow each other, and a turn with nothing a relay can be given.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096,\"system\":\"S\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"first\"},{\"role\":\"user\",\"content\":\"second\"},"
                + "{\"role\":\"assistant\",\"content\":\"ok\"},{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"\"}]}]}",
            // No system prompt at all, a string content, and a prefilled answer at the end.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096,\"messages\":["
                + "{\"role\":\"user\",\"content\":\"complete this: roses are\"},{\"role\":\"assistant\",\"content\":\"red,\"}]}",
            // A system prompt of cached blocks only (no billing header).
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096,\"system\":[{\"type\":\"text\",\"text\":\"one\"},"
                + "{\"type\":\"text\",\"text\":\"two\",\"cache_control\":{\"type\":\"ephemeral\",\"ttl\":\"1h\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
            // A streamed request whose system prompt is the billing header alone, which the sanitizer leaves out of a relay's body:
            // the text the plugins add is then the whole of its system prompt.
            "{\"model\":\"claude-sonnet-4.5\",\"max_tokens\":4096,\"stream\":true,\"system\":[{\"type\":\"text\","
                + "\"text\":\"x-anthropic-billing-header: cc_version=2.1.0; cch=abc123;\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
    }

    @Test
    void theBodiesOfRealMessagesRequestsPassTheLintAndAreCanonicalOnceTheTextIsInThem() {
        int checked = 0;
        for (String text : messagesRequests()) {
            JsonNode request = read(text);
            SystemPromptInjector.Injected injected = injected(native_.messagesToChat(request), "ANTHROPIC_MESSAGES", "/v1/messages");
            assertThat(injected.relay()).as(text).isNotNull();
            for (Settings member : members()) {
                Wire wire = ChatCanonicalizer.canonicalize(
                    ChatWireSanitizer.sanitize(relayConverter.toChat(request), ChatWireSanitizer.entryDigest(request), member, null),
                    member);
                assertThat(StrictChatLint.problems(wire.body())).as("without the text: " + text).isEmpty();

                ObjectNode sent = injected.relay().apply(wire.body());

                String where = member + " on " + text;
                assertThat(sent).as(where).isNotSameAs(wire.body());
                assertThat(StrictChatLint.problems(sent)).as(where).isEmpty();
                assertThat(ChatCanonicalizer.canonicalize(new Wire(sent, wire.degraded()), member).body())
                    .as("a fixed point of the canonicalizer: " + where).isEqualTo(sent);
                for (String section : List.of(BEFORE, AFTER, FIRST, LAST)) {
                    assertThat(occurrences(sent, section)).as(section + " in " + where).isEqualTo(1);
                }
                assertThat(sent.path("messages").get(0).path("role").asString()).as(where).isEqualTo("system");
                assertThat(textOf(sent.path("messages").get(0))).as(where).startsWith(BEFORE).endsWith(AFTER);
                // The body the sanitizer made is not edited, and nothing of the client's is lost: its text is still in the body.
                assertThat(wire.body().toString()).as(where).doesNotContain(BEFORE);
                checked++;
            }
        }
        assertThat(checked).isEqualTo(messagesRequests().size() * members().size());
    }

    @Test
    void theBodiesOfRealGeminiRequestsPassTheLintAndAreCanonicalOnceTheTextIsInThem() {
        List<String> requests = List.of(
            "{\"systemInstruction\":{\"parts\":[{\"text\":\"You are a careful assistant\"}]},\"contents\":["
                + "{\"role\":\"user\",\"parts\":[{\"text\":\"list the files\"}]}],"
                + "\"tools\":[{\"functionDeclarations\":[{\"name\":\"run_shell_command\",\"description\":\"Runs a command\"}]}]}",
            "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"run two\"}]},"
                + "{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"run_shell_command\",\"args\":{\"command\":\"a\"}}},"
                + "{\"functionCall\":{\"name\":\"run_shell_command\",\"args\":{\"command\":\"b\"}}}]},"
                + "{\"role\":\"user\",\"parts\":[{\"functionResponse\":{\"name\":\"run_shell_command\",\"response\":{\"output\":\"1\"}}},"
                + "{\"functionResponse\":{\"name\":\"run_shell_command\",\"response\":{\"output\":\"2\"}}},"
                + "{\"inlineData\":{\"mimeType\":\"image/png\",\"data\":\"iVBORw0KGgo=\"}}]}],"
                + "\"tools\":[{\"functionDeclarations\":[{\"name\":\"run_shell_command\",\"description\":\"Runs a command\"}]}]}");
        for (String text : requests) {
            JsonNode request = read(text);
            ObjectNode nativeChat = new tech.starryapi.platform.gemini.GeminiRequestAdapter(json)
                .generateContentToChat("gemini-2.5-pro", request);
            SystemPromptInjector.Injected injected = injected(nativeChat, "GEMINI_GENERATE_CONTENT",
                "/v1beta/models/gemini-2.5-pro:generateContent");
            assertThat(injected.relay()).as(text).isNotNull();
            for (Settings member : members()) {
                Wire wire = ChatCanonicalizer.canonicalize(
                    ChatWireSanitizer.sanitize(geminiConverter.toChat("gemini-2.5-pro", request),
                        ChatWireSanitizer.entryDigest(request), member, null), member);

                ObjectNode sent = injected.relay().apply(wire.body());

                String where = member + " on " + text;
                assertThat(StrictChatLint.problems(sent)).as(where).isEmpty();
                assertThat(ChatCanonicalizer.canonicalize(new Wire(sent, wire.degraded()), member).body())
                    .as("a fixed point of the canonicalizer: " + where).isEqualTo(sent);
                for (String section : List.of(BEFORE, AFTER, FIRST, LAST)) {
                    assertThat(occurrences(sent, section)).as(section + " in " + where).isEqualTo(1);
                }
            }
        }
    }

    private static int occurrences(JsonNode body, String text) {
        String all = body.toString();
        int count = 0;
        for (int at = all.indexOf(text); at >= 0; at = all.indexOf(text, at + text.length())) {
            count++;
        }
        return count;
    }

    /** The text of a message, whatever the form of its content. */
    private static String textOf(JsonNode message) {
        JsonNode content = message.path("content");
        if (content.isString()) {
            return content.asString();
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            text.append(text.isEmpty() ? "" : "\n\n").append(part.path("text").asString(""));
        }
        return text.toString();
    }
}
