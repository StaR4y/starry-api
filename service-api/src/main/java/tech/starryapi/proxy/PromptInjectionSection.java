package tech.starryapi.proxy;

/**
 * One block of text to add to the caller's request.
 *
 * <p>Where it goes is two choices. {@code place} says which text it is added to — the system prompt, or the first or the
 * last {@code user} message — and {@code mode} says where in that text: before it, after it, or (system prompt only)
 * instead of it. Sections of every place are applied in one sequence in ascending {@code order}, and each is placed
 * relative to the text as the sections before it left it.
 *
 * @param order sections are applied in ascending order, so a provider can put a persona before a scope note
 * @param mode {@link #MODE_BEFORE}, {@link #MODE_AFTER} or {@link #MODE_REPLACE} relative to the text that is already
 *     there. A user message is never replaced: {@code replace} on one is refused ({@link PromptInjectionOutcome#REASON_UNSUPPORTED})
 * @param text the text itself; blank sections are dropped
 * @param source a short label for logs and diagnostics, never the text
 * @param place {@link #PLACE_SYSTEM}, {@link #PLACE_FIRST_USER} or {@link #PLACE_LAST_USER}; anything else means the
 *     system prompt
 * @param skipIfContains when not blank, the section is not applied where the text it would go into already contains
 *     this marker, so that a request that has passed through two gateways, or a client that already says it, is not
 *     told twice
 */
public record PromptInjectionSection(
    int order,
    String mode,
    String text,
    String source,
    String place,
    String skipIfContains
) {
    public static final String MODE_BEFORE = "before";
    public static final String MODE_AFTER = "after";
    public static final String MODE_REPLACE = "replace";

    public static final String PLACE_SYSTEM = "system";
    public static final String PLACE_FIRST_USER = "first-user";
    public static final String PLACE_LAST_USER = "last-user";

    public PromptInjectionSection {
        place = place == null || place.isBlank() ? PLACE_SYSTEM : place;
        skipIfContains = skipIfContains == null ? "" : skipIfContains;
    }

    /** A section for the system prompt without a marker: the only kind every release of the extension point has had. */
    public PromptInjectionSection(int order, String mode, String text, String source) {
        this(order, mode, text, source, PLACE_SYSTEM, "");
    }
}
