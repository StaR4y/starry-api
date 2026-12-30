package tech.starryapi.proxy;

import java.util.List;

/**
 * A dry run of the gateway's own merge, for a provider that wants to show what its sections would do to a request without
 * sending one. Plugins get it as a service ({@code context().service(PromptInjectionPreview.class)}).
 *
 * <p>It runs the same code that merges a live request — order, {@code before}/{@code after}/{@code replace}, places,
 * markers and the byte budget — over a sample conversation, so the preview can not drift from what traffic gets. It
 * touches nothing: no provider is called, no request is made, nothing is logged as traffic.
 */
public interface PromptInjectionPreview {

    /** False when the operator has switched prompt injection off for the whole gateway; providers are then not asked. */
    boolean enabled();

    /** The most UTF-8 bytes of text the gateway adds to one request, all providers together. */
    int maxBytes();

    /**
     * @param target the request the sections were chosen for
     * @param clientSystem the system prompt the sample client sent; blank for a client that sent none
     * @param userMessages the {@code user} messages of the sample conversation, oldest first; may be empty
     * @param sections the sections to merge, as a provider's {@link PromptInjectionProvider#sections} returned them
     */
    Result preview(PromptInjectionTarget target, String clientSystem, List<String> userMessages,
                   List<PromptInjectionSection> sections);

    /**
     * A piece of a merged text and where it came from.
     *
     * @param source {@code ""} for the client's own text, otherwise the {@link PromptInjectionSection#source()} that added it
     * @param text the text of the piece
     */
    record Segment(String source, String text) {
        public Segment {
            source = source == null ? "" : source;
            text = text == null ? "" : text;
        }

        public boolean injected() {
            return !source.isEmpty();
        }
    }

    /**
     * @param system the system prompt as it would be sent, in order; the pieces are joined by a blank line. Empty when
     *     the result has no system prompt at all
     * @param users for each sample user message, in the order given, the message as it would be sent, in order, joined
     *     by a blank line
     * @param outcomes one per section that was given, in the order the gateway applied them
     * @param injectedBytes the UTF-8 size of the text that was added
     */
    record Result(List<Segment> system, List<List<Segment>> users, List<PromptInjectionOutcome> outcomes,
                  int injectedBytes) {
        public Result {
            system = system == null ? List.of() : List.copyOf(system);
            users = users == null ? List.of() : users.stream().map(List::copyOf).toList();
            outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
        }
    }
}
