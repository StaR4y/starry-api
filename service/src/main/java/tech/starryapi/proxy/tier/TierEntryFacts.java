package tech.starryapi.proxy.tier;

import java.util.Objects;
import java.util.function.UnaryOperator;
import tech.starryapi.platform.xproto.ChatWireSanitizer;
import tech.starryapi.platform.xproto.ChatWireSanitizer.Wire;
import tech.starryapi.platform.xproto.PairRegistry;
import tech.starryapi.platform.xproto.RequestFeatureDetector;
import tech.starryapi.platform.xproto.RequestFeatureDetector.Detected;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a relay needs to know of the request as the client sent it (design 3, step 5b and 7.9): the features it asks for,
 * and what the sanitizer reads of the original body. The body of a Messages or Gemini request is converted to a Chat body
 * before anything is planned, and that conversion drops what the policy has to name (images, server tools,
 * {@code output_config}), so this is taken from the original and the original is let go: neither part refers to the body,
 * and a body with large base64 images is not kept alive for the minutes an upstream call can take.
 *
 * <p>The Responses entry is planned over its own body: that is what its native accounts are sent, what the reservation is
 * sized from (it counts the reasoning of the history, which a relay is not given) and what names the session. A relay is
 * given a Chat body made from it (design 7.6), which {@code chatConversion} makes when a relay is looked at.
 *
 * <p>The Gemini entry is planned over the Chat body its own conversion makes, which is text and nothing else (what Kiro and
 * the Anthropic keys read), and a relay is given the body {@code GeminiChatConverter} makes of the original (design 7.6), as
 * a Messages relay is the one {@code AnthropicChatWireConverter} makes: the conversion has to be made before the original is
 * let go, so {@code chatConversion} hands out that body, under the output limit the planned one is held to, and the facts
 * keep it (the images a relay may be given are in it) until the request is planned. Nothing needs it after: a relay that was
 * chosen holds the body it is sent.
 *
 * @param detected the features of the request, with the entry they were found for
 * @param entryDigest what {@link ChatWireSanitizer#sanitize} reads of the original body ({@link
 *     ChatWireSanitizer#entryDigest}); null for the Chat entry, whose Chat body is the client's own
 * @param chatConversion how the body the request is planned over is made into the Chat body a relay is given; null when
 *     that body already is one (the Chat entry). Messages and Gemini hand out the body their converter made of the original
 *     at the entry, under the output limit the planned body is held to, until the request is planned ({@link #release})
 * @param gatewayOutput whether the output limit of the planned body is one the gateway chose and not the client: the
 *     default of the model, which a Responses request that names no limit is given (design 7.10). A relay is not
 *     given it: its output is the maximum its mapping states, or 4,096 ({@link XpEligibility}). A limit the client
 *     wrote, and the 4,096 the other entries give, are sent to a relay as they are
 * @param promptInjection what plugins add to the prompt of the request ({@code PromptInjectionProvider}), as the Chat body
 *     of a relay takes it: it is handed the body the sanitizer and the canonicalizer made for a member, and gives it back
 *     with the injected text in it, the same body when nothing is added. Null when nothing is added, and when the body a
 *     relay is given is the planned body, which carries the injected text already (the Chat entry; a Messages entry whose
 *     facade has no converter). The Messages and Gemini entries are planned over the Chat body their native conversion made,
 *     which the injection was made into, but their relays are given the body their own converter made of the original,
 *     which it was not: the same injection is made into that body, after the sanitizer (which tells the system prompt of
 *     Claude Code from its billing header by the text the conversion made of it) and the canonicalizer, and before the body
 *     is linted and its input is estimated, so that the text is in what the relay is sent, in the estimate its window is
 *     judged by and in the reservation of its tier ({@link XpEligibility}). It never edits the body it is given
 */
public record TierEntryFacts(
    Detected detected,
    JsonNode entryDigest,
    UnaryOperator<JsonNode> chatConversion,
    boolean gatewayOutput,
    UnaryOperator<ObjectNode> promptInjection
) {

    public TierEntryFacts {
        Objects.requireNonNull(detected, "detected");
    }

    /** Facts for a request to which no plugin adds anything that its relays would miss. */
    public TierEntryFacts(Detected detected, JsonNode entryDigest, UnaryOperator<JsonNode> chatConversion, boolean gatewayOutput) {
        this(detected, entryDigest, chatConversion, gatewayOutput, null);
    }

    /** Facts for a request whose output limit is not the gateway's own, planned over a body that is converted for a relay. */
    public TierEntryFacts(Detected detected, JsonNode entryDigest, UnaryOperator<JsonNode> chatConversion) {
        this(detected, entryDigest, chatConversion, false);
    }

    /** Facts for a request that is planned over a Chat body. */
    public TierEntryFacts(Detected detected, JsonNode entryDigest) {
        this(detected, entryDigest, null);
    }

    /** @param clientBody the request as the client sent it; the Chat entry's body is its own Chat body */
    public static TierEntryFacts of(TierEntry entry, JsonNode clientBody) {
        PairRegistry.Entry registryEntry = PairRegistry.Entry.valueOf(entry.name());
        Detected detected = RequestFeatureDetector.detect(registryEntry, clientBody);
        return new TierEntryFacts(detected, registryEntry == PairRegistry.Entry.CHAT ? null : ChatWireSanitizer.entryDigest(clientBody));
    }

    /** A conversion that holds a body of its own, and lets it go on {@link #release}. */
    public interface Releasable {

        void release();
    }

    /**
     * Lets go of the body the conversion holds, if it holds one: the facts are used by the plan of the request and by nothing
     * after it, and a request that was planned holds the bodies of the relays it chose in its plan. A conversion asked after
     * this fails.
     */
    public void release() {
        if (chatConversion instanceof Releasable held) {
            held.release();
        }
    }

    /** The same facts, with the conversion that makes the planned body into the Chat body of a relay. */
    public TierEntryFacts withChatConversion(UnaryOperator<JsonNode> conversion) {
        return new TierEntryFacts(detected, entryDigest, conversion, gatewayOutput, promptInjection);
    }

    /** The same facts, saying whether the output limit of the planned body is the gateway's own. */
    public TierEntryFacts withGatewayOutput(boolean gatewayOutput) {
        return new TierEntryFacts(detected, entryDigest, chatConversion, gatewayOutput, promptInjection);
    }

    /** The same facts, with the injection that puts the text plugins add to the prompt into the Chat body of a relay. */
    public TierEntryFacts withPromptInjection(UnaryOperator<ObjectNode> injection) {
        return new TierEntryFacts(detected, entryDigest, chatConversion, gatewayOutput, injection);
    }

    /**
     * The body a member is sent, with what plugins add to the prompt in it; the same wire when there is nothing to add. The
     * degraded features are the sanitizer's and the canonicalizer's and stay as they were: an addition is no loss.
     */
    Wire prompted(Wire wire) {
        if (promptInjection == null) {
            return wire;
        }
        ObjectNode injected = promptInjection.apply(wire.body());
        return injected == wire.body() ? wire : new Wire(injected, wire.degraded());
    }

    /**
     * The Chat body a relay is given of the request: the body it was planned over when that is one, else its conversion.
     * It may fail; the caller treats a body that cannot be made as a conversion the relay cannot serve.
     */
    JsonNode chatBody(JsonNode planned) {
        return chatConversion == null ? planned : chatConversion.apply(planned);
    }
}
