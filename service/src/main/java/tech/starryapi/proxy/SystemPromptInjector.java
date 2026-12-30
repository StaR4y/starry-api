package tech.starryapi.proxy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tech.starryapi.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Splices provider sections into the caller's request before it is dispatched.
 *
 * <p>Every inbound protocol is converted to the same chat shape before dispatch — {@code messagesToChat} and
 * {@code generateContentToChat} both put the client's system prompt in {@code messages[0]} with role {@code system} —
 * so one merge point covers OpenAI Chat Completions, Anthropic Messages and Gemini GenerateContent alike. A section
 * is added to the system prompt, to the first {@code user} message or to the last one ({@link PromptInjectionSection#place()}),
 * before or after the text that is already there; only the system prompt can be replaced. A request with no system
 * message gets one inserted at the front; a request whose {@code messages} is missing or malformed is left for the
 * normal validation to reject.
 *
 * <p>The merge is two steps over plain text. {@link #plan} decides, section by section in ascending order, what goes
 * where and what is skipped and why (a marker already present, no user message, the byte budget); it does not look at
 * JSON at all, which is what lets {@link #preview} run the very same decisions over a sample conversation. The JSON
 * of the request is only touched by {@link #apply}, which copies the top-level fields and the messages that change and
 * shares everything else with the request the client sent (a request can carry megabytes of images). The caller's own
 * text is never overwritten unless a section asks for {@link PromptInjectionSection#MODE_REPLACE}, and the injected
 * text is counted into billing because the body that is dispatched carries it.
 *
 * <p>A Messages or Gemini request that a cross-protocol relay may serve is given a second body, made by the converter of the
 * relays out of the original request and not out of the chat shape above. What was decided for the request is then put into
 * that body too ({@link Injected#relay}, which replays the plan's placements instead of deciding again), so the relay
 * is sent the text the other accounts are, the providers are asked and told once, and the tokens the relay is estimated
 * and reserved for count that text.
 */
@Component
public class SystemPromptInjector implements PromptInjectionPreview {
    private static final Logger LOG = LoggerFactory.getLogger(SystemPromptInjector.class);
    private static final int DEFAULT_MAX_BYTES = 64 * 1024;
    private static final int MAX_USER_AGENT = 200;
    /** The source a section that names none is given: what marks a piece of text as injected is a non-empty source. */
    private static final String UNNAMED_SOURCE = "unnamed";
    /** A model id or a path longer than this is no request the gateway will serve: validation turns it away, providers are not asked. */
    private static final int MAX_FACT_CHARS = 1024;
    private static final long WARN_EVERY_MS = 60_000L;
    private static final String SEPARATOR = "\n\n";
    private static final String SYSTEM_ROLE = "system";
    private static final String USER_ROLE = "user";
    private static final String DEVELOPER_ROLE = "developer";

    private final PromptInjectionRegistry registry;
    private final ObjectMapper json;
    private final boolean enabled;
    private final int maxBytes;
    /** When a skipped section was last logged, per source and reason: a rule that never fits must not log on every request. */
    private final Map<String, Long> warned = new ConcurrentHashMap<>();

    public SystemPromptInjector(
        PromptInjectionRegistry registry,
        ObjectMapper json,
        @Value("${starry.proxy.prompt-injection.enabled:true}") boolean enabled,
        @Value("${starry.proxy.prompt-injection.max-bytes:65536}") int maxBytes
    ) {
        this.registry = registry;
        this.json = json;
        this.enabled = enabled;
        this.maxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public int maxBytes() {
        return maxBytes;
    }

    /** Returns the request the gateway should dispatch: the same instance when nothing applies. */
    public JsonNode inject(JsonNode request, String responseMode, String path, String apiKeyId) {
        return inject(request, responseMode, path, apiKeyId, "");
    }

    /**
     * @param userAgent the caller's {@code User-Agent}; passed on to providers (cleaned and cut to 200 characters) so that a
     *     provider can tell one client application from another
     */
    public JsonNode inject(JsonNode request, String responseMode, String path, String apiKeyId, String userAgent) {
        return injectFor(request, responseMode, path, apiKeyId, userAgent).request();
    }

    /**
     * What {@link #injectFor} made of a request.
     *
     * @param request what the gateway dispatches to its own accounts: the request it was given, the same instance, when
     *     nothing was added to it
     * @param relay puts the same text into the Chat body that is made for a relay of the same conversation, a body of another
     *     shape than {@code request} (see {@link SystemPromptInjector#injectFor}); it never edits the body it is given, and
     *     gives it back as it is when it cannot put the text in. Null when nothing was added to the request
     */
    public record Injected(JsonNode request, UnaryOperator<ObjectNode> relay) {

        static Injected unchanged(JsonNode request) {
            return new Injected(request, null);
        }
    }

    /**
     * As {@link #inject}, and with what a relay needs to be given the same text. A Messages or Gemini request that a relay
     * serves is planned over the request this method returns, but the relay is sent the Chat body its own converter made of
     * the original request, and sanitized, which the injection never saw: the relay of the request is given the text by
     * {@link Injected#relay}, once its body is made. The providers are asked, and told what became of their sections, here and
     * only here: the decisions (which sections go in, what is already there, what the byte budget allows) are made once over
     * the request, and the relay is given the text that was decided on, however many bodies are made for it.
     */
    public Injected injectFor(JsonNode request, String responseMode, String path, String apiKeyId, String userAgent) {
        if (!enabled || !(request instanceof ObjectNode object)) {
            return Injected.unchanged(request);
        }
        List<PromptInjectionProvider> providers = registry.providers();
        if (providers.isEmpty()) {
            return Injected.unchanged(request);
        }
        String protocol = protocolOf(responseMode);
        if (protocol == null) {
            return Injected.unchanged(request);
        }
        Conversation conversation = Conversation.of(object.get("messages"));
        String model = object.path("model").asString("");
        if (conversation == null || model.length() > MAX_FACT_CHARS || (path != null && path.length() > MAX_FACT_CHARS)) {
            return Injected.unchanged(request);
        }
        PromptInjectionTarget target = new PromptInjectionTarget(
            protocol,
            model,
            apiKeyId == null ? "" : apiKeyId,
            path,
            object.path("stream").asBoolean(false),
            cleanUserAgent(userAgent),
            object.path("tools").isArray() && !object.path("tools").isEmpty(),
            !conversation.systemText().isBlank() || conversation.developerText()
        );
        List<Candidate> candidates = ask(providers, target);
        if (candidates.isEmpty()) {
            return Injected.unchanged(request);
        }
        Plan plan = plan(candidates, conversation.systemText(), conversation.systemIndex() >= 0,
            conversation.userIndexes().length, conversation::userText);
        ObjectNode merged;
        try {
            merged = plan.applied == 0 ? null : apply(object, conversation, plan);
        } catch (RuntimeException failure) {
            // A merge that goes wrong must cost the request its injection, never the request.
            LOG.warn("prompt injection could not be applied: {}", failure.toString());
            return Injected.unchanged(request);
        }
        report(providers, candidates, plan, target);
        if (merged == null) {
            return Injected.unchanged(request);
        }
        LOG.debug("prompt injection applied: protocol={} sections={} bytes={}", protocol, plan.applied,
            plan.injectedBytes);
        // The placements are fixed from here on (the plan is not changed after it is made), so the relay may use them from
        // any thread and any number of times.
        List<Placement> placements = List.copyOf(plan.placements);
        return new Injected(merged, body -> replay(body, placements));
    }

    @Override
    public Result preview(PromptInjectionTarget target, String clientSystem, List<String> userMessages,
                          List<PromptInjectionSection> sections) {
        List<Candidate> candidates = new ArrayList<>();
        for (PromptInjectionSection section : sections == null ? List.<PromptInjectionSection>of() : sections) {
            if (section != null) {
                candidates.add(new Candidate(null, section));
            }
        }
        String system = clientSystem == null ? "" : clientSystem;
        List<String> users = userMessages == null ? List.of() : userMessages.stream()
            .map(message -> message == null ? "" : message).toList();
        Plan plan = plan(candidates, system, !system.isBlank(), users.size(), users::get);
        List<List<Segment>> shown = new ArrayList<>();
        for (int position = 0; position < users.size(); position++) {
            shown.add(visible(plan.userSegments(position, users::get)));
        }
        return new Result(visible(plan.system), shown, plan.ordered, plan.injectedBytes);
    }

    // ------------------------------------------------------------------------------------------------ providers

    private List<Candidate> ask(List<PromptInjectionProvider> providers, PromptInjectionTarget target) {
        List<Candidate> candidates = new ArrayList<>();
        for (PromptInjectionProvider provider : providers) {
            try {
                List<PromptInjectionSection> fromProvider = provider.sections(target);
                if (fromProvider == null) {
                    continue;
                }
                for (PromptInjectionSection section : fromProvider) {
                    if (section != null) {
                        candidates.add(new Candidate(provider, section));
                    }
                }
            } catch (RuntimeException | LinkageError failure) {
                // A broken provider must not take traffic down with it.
                warnOften("provider:" + provider.getClass().getName(), "prompt injection provider "
                    + provider.getClass().getSimpleName() + " failed: " + failure.getClass().getSimpleName());
            }
        }
        return candidates;
    }

    /** Tells each provider what became of its sections, in the order it returned them. */
    private void report(List<PromptInjectionProvider> providers, List<Candidate> candidates, Plan plan,
                        PromptInjectionTarget target) {
        Map<PromptInjectionProvider, List<PromptInjectionOutcome>> byProvider = new IdentityHashMap<>();
        for (int index = 0; index < candidates.size(); index++) {
            byProvider.computeIfAbsent(candidates.get(index).provider(), ignored -> new ArrayList<>())
                .add(plan.byCandidate[index]);
        }
        for (PromptInjectionProvider provider : providers) {
            List<PromptInjectionOutcome> outcomes = byProvider.get(provider);
            if (outcomes == null) {
                continue;
            }
            try {
                provider.outcomes(target, List.copyOf(outcomes));
            } catch (RuntimeException | LinkageError failure) {
                warnOften("outcomes:" + provider.getClass().getName(), "prompt injection provider "
                    + provider.getClass().getSimpleName() + " could not take its outcomes: "
                    + failure.getClass().getSimpleName());
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ plan

    private record Candidate(PromptInjectionProvider provider, PromptInjectionSection section) {}

    /**
     * One section as the plan put it: where ({@code place}, one of the {@code PLACE_*} values), how ({@code mode}, one of the
     * {@code MODE_*} values) and as which piece of text. A section that a later replace took away is not one any more (it is
     * reported as skipped and its bytes are the budget's again), so its placement is dropped with it: the placements of a plan
     * are the sections that are in the request, in the order they were applied.
     */
    private record Placement(String place, String mode, Segment segment) {}

    /** What the merge decided, in text only. The client's own text is the segment with an empty source. */
    private static final class Plan {
        final List<Segment> system = new ArrayList<>();
        /** Only the user messages a section went to: the text of the others is never read. */
        final Map<Integer, List<Segment>> users = new HashMap<>();
        final Set<Integer> userTouched = new HashSet<>();
        /** The sections that were applied, in the order they were applied: what puts the same text into another body ({@link #replay}). */
        final List<Placement> placements = new ArrayList<>();
        final PromptInjectionOutcome[] byCandidate;
        final List<PromptInjectionOutcome> ordered = new ArrayList<>();
        boolean systemTouched;
        int applied;
        int injectedBytes;

        Plan(int candidates) {
            this.byCandidate = new PromptInjectionOutcome[candidates];
        }

        List<Segment> userSegments(int position, IntFunction<String> userText) {
            return users.computeIfAbsent(position, ignored -> {
                List<Segment> segments = new ArrayList<>();
                segments.add(new Segment("", userText.apply(position)));
                return segments;
            });
        }
    }

    /**
     * @param userCount how many {@code user} messages the conversation has
     * @param userText the text of the {@code user} message at a position, asked only for a message a section goes to (a
     *     conversation can be megabytes of text, and most of it is never looked at)
     */
    private Plan plan(List<Candidate> candidates, String systemText, boolean systemPresent, int userCount,
                      IntFunction<String> userText) {
        Plan plan = new Plan(candidates.size());
        if (systemPresent) {
            plan.system.add(new Segment("", systemText));
        }

        List<Integer> sequence = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            sequence.add(index);
        }
        // The sort is stable: sections of one order keep the order in which providers were registered and returned them.
        sequence.sort(Comparator.comparingInt(index -> candidates.get(index).section().order()));

        // What a replace has to undo: which candidate put a segment there, where its outcome is, and how many bytes it used.
        java.util.Map<Segment, Integer> candidateOf = new IdentityHashMap<>();
        int[] orderedAt = new int[candidates.size()];
        int[] appliedBytes = new int[candidates.size()];
        int budget = maxBytes;
        for (int index : sequence) {
            PromptInjectionSection section = candidates.get(index).section();
            String text = section.text() == null ? "" : section.text().strip();
            String place = placeOf(section);
            String mode = modeOf(section);
            String refused = null;
            List<Segment> segments = null;
            int userPosition = -1;

            if (text.isEmpty()) {
                refused = PromptInjectionOutcome.REASON_EMPTY;
            } else if (!PromptInjectionSection.PLACE_SYSTEM.equals(place)
                && PromptInjectionSection.MODE_REPLACE.equals(mode)) {
                refused = PromptInjectionOutcome.REASON_UNSUPPORTED;
            } else if (PromptInjectionSection.PLACE_SYSTEM.equals(place)) {
                segments = plan.system;
            } else if (userCount == 0) {
                refused = PromptInjectionOutcome.REASON_NO_USER;
            } else {
                userPosition = PromptInjectionSection.PLACE_FIRST_USER.equals(place) ? 0 : userCount - 1;
                segments = plan.userSegments(userPosition, userText);
            }

            int bytes = text.getBytes(StandardCharsets.UTF_8).length;
            if (refused == null && !section.skipIfContains().isBlank()
                && contains(segments, section.skipIfContains())) {
                refused = PromptInjectionOutcome.REASON_PRESENT;
            }
            if (refused == null && bytes > budget) {
                refused = PromptInjectionOutcome.REASON_BUDGET;
                warnOften("budget:" + section.source(), "prompt injection section from " + section.source()
                    + " skipped: " + bytes + " bytes do not fit the remaining " + budget + " byte budget");
            }

            PromptInjectionOutcome outcome;
            if (refused != null) {
                outcome = PromptInjectionOutcome.skipped(section, refused);
            } else {
                budget -= bytes;
                // A section without a source would look like the client's own text to everything that tells the two apart.
                Segment segment = new Segment(section.source() == null || section.source().isBlank()
                    ? UNNAMED_SOURCE : section.source(), text);
                switch (mode) {
                    case PromptInjectionSection.MODE_REPLACE -> {
                        for (Segment wiped : segments) {
                            Integer earlier = candidateOf.remove(wiped);
                            if (earlier != null) {
                                // Its text is gone with the system prompt: it is not in the request, and what it used is free again.
                                PromptInjectionOutcome undone = PromptInjectionOutcome.skipped(
                                    candidates.get(earlier).section(), PromptInjectionOutcome.REASON_REPLACED);
                                plan.byCandidate[earlier] = undone;
                                plan.ordered.set(orderedAt[earlier], undone);
                                budget += appliedBytes[earlier];
                                plan.injectedBytes -= appliedBytes[earlier];
                                plan.applied--;
                                // And it is not put into the body of a relay either.
                                plan.placements.removeIf(placement -> placement.segment() == wiped);
                            }
                        }
                        segments.clear();
                        segments.add(segment);
                    }
                    case PromptInjectionSection.MODE_BEFORE -> segments.add(0, segment);
                    default -> segments.add(segment);
                }
                if (userPosition < 0) {
                    plan.systemTouched = true;
                } else {
                    plan.userTouched.add(userPosition);
                }
                plan.applied++;
                plan.injectedBytes += bytes;
                plan.placements.add(new Placement(place, mode, segment));
                candidateOf.put(segment, index);
                appliedBytes[index] = bytes;
                orderedAt[index] = plan.ordered.size();
                outcome = PromptInjectionOutcome.applied(section);
            }
            plan.byCandidate[index] = outcome;
            plan.ordered.add(outcome);
        }
        return plan;
    }

    /** Logs a warning at most once a minute per {@code key}: a failure that repeats on every request must not flood the log. */
    private void warnOften(String key, String message) {
        long now = System.currentTimeMillis();
        Long last = warned.get(key);
        if (last == null || now - last >= WARN_EVERY_MS) {
            if (warned.size() > 256) {
                warned.clear();
            }
            warned.put(key, now);
            LOG.warn(message);
        }
    }

    private static String placeOf(PromptInjectionSection section) {
        return switch (section.place().trim().toLowerCase(Locale.ROOT)) {
            case PromptInjectionSection.PLACE_FIRST_USER -> PromptInjectionSection.PLACE_FIRST_USER;
            case PromptInjectionSection.PLACE_LAST_USER -> PromptInjectionSection.PLACE_LAST_USER;
            default -> PromptInjectionSection.PLACE_SYSTEM;
        };
    }

    private static String modeOf(PromptInjectionSection section) {
        String raw = section.mode() == null ? "" : section.mode().trim().toLowerCase(Locale.ROOT);
        return switch (raw) {
            case PromptInjectionSection.MODE_BEFORE, PromptInjectionSection.MODE_REPLACE -> raw;
            default -> PromptInjectionSection.MODE_AFTER;
        };
    }

    /**
     * Whether the text the pieces make together contains {@code marker}. A marker without a line break can not span two
     * pieces (they are a blank line apart), so each piece is searched on its own and nothing is copied; one with a line break
     * is searched in the joined text.
     */
    private static boolean contains(List<Segment> segments, String marker) {
        if (marker.indexOf('\n') >= 0) {
            return joined(segments).contains(marker);
        }
        for (Segment segment : segments) {
            if (segment.text().contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** The non-blank pieces of a text, a blank line apart. */
    private static String joined(List<Segment> segments) {
        StringBuilder text = new StringBuilder();
        for (Segment segment : segments) {
            if (segment.text().isBlank()) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append(SEPARATOR);
            }
            text.append(segment.text());
        }
        return text.toString();
    }

    /** The pieces a reader should see: the client's own blank text is not one. */
    private static List<Segment> visible(List<Segment> segments) {
        return segments.stream().filter(segment -> !segment.text().isBlank()).toList();
    }

    // ------------------------------------------------------------------------------------------------ apply

    /** The messages of a request in the terms the plan needs: the system text, and which messages are the user's. */
    private record Conversation(ArrayNode messages, int systemIndex, String systemText, boolean developerText,
                                int[] userPositions, int[] userIndexes) {

        static Conversation of(JsonNode messages) {
            if (messages == null || !messages.isArray() || messages.isEmpty()) {
                return null;
            }
            int systemIndex = -1;
            String systemText = "";
            boolean developerText = false;
            int[] userPositions = new int[messages.size()];
            java.util.Arrays.fill(userPositions, -1);
            int[] userIndexes = new int[messages.size()];
            int users = 0;
            for (int index = 0; index < messages.size(); index++) {
                JsonNode message = messages.get(index);
                if (message == null || !message.isObject()) {
                    continue;
                }
                String role = message.path("role").asString("");
                if (SYSTEM_ROLE.equals(role) && systemIndex < 0) {
                    systemIndex = index;
                    systemText = textOf(message.get("content"));
                } else if (USER_ROLE.equals(role)) {
                    userPositions[index] = users;
                    userIndexes[users++] = index;
                } else if (DEVELOPER_ROLE.equals(role) && !developerText) {
                    // Newer OpenAI clients write their instructions as a developer message instead of a system one.
                    developerText = !textOf(message.get("content")).isBlank();
                }
            }
            return new Conversation((ArrayNode) messages, systemIndex, systemText, developerText, userPositions,
                java.util.Arrays.copyOf(userIndexes, users));
        }

        /** The text of the user message at a position among the user's messages. */
        String userText(int position) {
            return textOf(messages.get(userIndexes[position]).get("content"));
        }
    }

    private ObjectNode apply(ObjectNode request, Conversation conversation, Plan plan) {
        ArrayNode source = conversation.messages();
        ArrayNode rebuilt = JsonNodeFactory.instance.arrayNode();
        if (plan.systemTouched && conversation.systemIndex() < 0) {
            ObjectNode system = json.createObjectNode();
            system.put("role", SYSTEM_ROLE);
            system.put("content", joined(plan.system));
            rebuilt.add(system);
        }
        for (int index = 0; index < source.size(); index++) {
            JsonNode message = source.get(index);
            int userPosition = conversation.userPositions()[index];
            if (plan.systemTouched && index == conversation.systemIndex()) {
                rebuilt.add(withContent(message, contentOf(message.get("content"), plan.system)));
            } else if (userPosition >= 0 && plan.userTouched.contains(userPosition)) {
                rebuilt.add(withContent(message, contentOf(message.get("content"), plan.users.get(userPosition))));
            } else {
                rebuilt.add(message);
            }
        }
        ObjectNode copy = JsonNodes.shallowCopy(request);
        copy.set("messages", rebuilt);
        return copy;
    }

    private static ObjectNode withContent(JsonNode message, JsonNode content) {
        ObjectNode copy = JsonNodes.shallowCopy((ObjectNode) message);
        copy.set("content", content);
        return copy;
    }

    /**
     * The content of a message once its segments are merged. A string (or no content) becomes the joined string. A list of
     * parts keeps every part the client sent, untouched and in place — an image, a cache marker — and gets the injected
     * text as text parts around the client's own; a message whose client text was replaced has nothing of the client's to
     * keep and becomes the joined string.
     */
    private static JsonNode contentOf(JsonNode original, List<Segment> segments) {
        int client = -1;
        for (int index = 0; index < segments.size(); index++) {
            if (!segments.get(index).injected()) {
                client = index;
                break;
            }
        }
        if (client >= 0 && original != null && (original.isArray() || original.isObject())) {
            ArrayNode parts = JsonNodeFactory.instance.arrayNode();
            for (int index = 0; index < client; index++) {
                addText(parts, segments.get(index).text());
            }
            if (original.isArray()) {
                original.forEach(parts::add);
            } else {
                parts.add(original);
            }
            for (int index = client + 1; index < segments.size(); index++) {
                addText(parts, segments.get(index).text());
            }
            return parts;
        }
        return JsonNodeFactory.instance.stringNode(joined(segments));
    }

    private static void addText(ArrayNode parts, String text) {
        if (!text.isBlank()) {
            ObjectNode part = parts.addObject();
            part.put("type", "text");
            part.put("text", text);
        }
    }

    // ------------------------------------------------------------------------------------------------ relays

    /**
     * Puts into the Chat body made for a relay the text the plan put into the request: the sections it applied, in the order it
     * applied them, each before, after or instead of what the body has at its place. Nothing is decided again (a marker that was
     * there, the byte budget, what a section may go on): that was decided once, over the request every account of the gateway is
     * sent, so the relay is sent the very text the others are, whatever body is made for it. What differs is the body, so the
     * places are looked for in it: its system prompt is the sanitized one (the billing header of Claude Code is not in it) and
     * its first and last {@code user} message are those of the canonical history, in which turns of the user that follow each
     * other are one message. A section for a user message that the body has none of is left out. The body is not edited, and one
     * the text cannot be put into is returned as it is, which costs the relay the injection and not the request, as a merge
     * that goes wrong does for the others.
     *
     * <p>Every body that is made has its own text for the message a section is put on, as its own message: a string is joined
     * with the sections into a new string, and a list of parts keeps the parts the client sent (they are shared, as every
     * message the sections do not touch is) and gets text parts around them. So a request with a very large message that a
     * section is put on holds that text once more for each body that differs from the others in what the sanitizer makes of it
     * (the members of the tiers with other switches), until the upstream call is over.
     */
    private ObjectNode replay(ObjectNode body, List<Placement> placements) {
        try {
            Conversation conversation = Conversation.of(body.get("messages"));
            if (conversation == null) {
                return body;
            }
            Plan plan = new Plan(0);
            if (conversation.systemIndex() >= 0) {
                plan.system.add(new Segment("", conversation.systemText()));
            }
            // A list of parts is kept as the client sent it, so the text the pieces are joined from is needed only for a message
            // whose content is one string, and the text of the parts of a large message is not made again for every body.
            IntFunction<String> userText = position -> {
                JsonNode content = conversation.messages().get(conversation.userIndexes()[position]).get("content");
                return content != null && content.isString() ? content.asString("") : "";
            };
            int userCount = conversation.userIndexes().length;
            for (Placement placement : placements) {
                boolean system = PromptInjectionSection.PLACE_SYSTEM.equals(placement.place());
                boolean replace = PromptInjectionSection.MODE_REPLACE.equals(placement.mode());
                // The plan never places a section on a user message in this mode, and a user message is never replaced.
                if (!system && (userCount == 0 || replace)) {
                    continue;
                }
                int userPosition = system ? -1 : PromptInjectionSection.PLACE_FIRST_USER.equals(placement.place()) ? 0 : userCount - 1;
                List<Segment> segments = system ? plan.system : plan.userSegments(userPosition, userText);
                if (replace) {
                    segments.clear();
                    segments.add(placement.segment());
                } else if (PromptInjectionSection.MODE_BEFORE.equals(placement.mode())) {
                    segments.add(0, placement.segment());
                } else {
                    segments.add(placement.segment());
                }
                if (system) {
                    plan.systemTouched = true;
                } else {
                    plan.userTouched.add(userPosition);
                }
            }
            return plan.systemTouched || !plan.userTouched.isEmpty() ? apply(body, conversation, plan) : body;
        } catch (RuntimeException failure) {
            // Only the kind of failure is logged: what it carries may be the conversation.
            warnOften("relay", "prompt injection could not be put into the body of a relay: " + failure.getClass().getSimpleName());
            return body;
        }
    }

    // ------------------------------------------------------------------------------------------------ text helpers

    /** Reads string content or a content-part list; parts that are not text are ignored. */
    static String textOf(JsonNode content) {
        if (content == null || content.isNull()) {
            return "";
        }
        if (content.isString()) {
            return content.asString("");
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            String value = part.isString() ? part.asString("") : part.path("text").asString("");
            if (value.isEmpty()) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(value);
        }
        return text.toString();
    }

    /** What a provider is told of the client: printable, one line, at most {@value #MAX_USER_AGENT} characters. */
    static String cleanUserAgent(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        StringBuilder clean = new StringBuilder(Math.min(value.length(), MAX_USER_AGENT));
        for (int index = 0; index < value.length() && clean.length() < MAX_USER_AGENT; index++) {
            char character = value.charAt(index);
            clean.append(character < 0x20 || character == 0x7f ? ' ' : character);
        }
        return clean.toString().strip();
    }

    /** The protocol the caller spoke, from the response mode the endpoint pinned. */
    static String protocolOf(String responseMode) {
        if (responseMode == null) {
            return null;
        }
        return switch (responseMode) {
            case "OPENAI_CHAT" -> "openai";
            case "ANTHROPIC_MESSAGES" -> "anthropic";
            case "GEMINI_GENERATE_CONTENT" -> "gemini";
            default -> null;
        };
    }
}
