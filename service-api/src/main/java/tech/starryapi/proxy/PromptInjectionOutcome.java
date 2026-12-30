package tech.starryapi.proxy;

/**
 * What the gateway did with one section a provider returned, reported back through
 * {@link PromptInjectionProvider#outcomes}. A provider can not see this from its own side: whether a section went in
 * depends on the request the provider never sees (a marker already there, no user message to put it on) and on the
 * byte budget the gateway keeps for everything the providers add together.
 *
 * @param section the section as the provider returned it
 * @param applied whether it was added to the request
 * @param reason empty when applied, otherwise one of the {@code REASON_*} codes
 */
public record PromptInjectionOutcome(PromptInjectionSection section, boolean applied, String reason) {
    /** The sections before it had used the byte budget of the request; this one is skipped, never cut short. */
    public static final String REASON_BUDGET = "budget";
    /** The section's {@code skipIfContains} marker was already in the text it would have gone into. */
    public static final String REASON_PRESENT = "already-present";
    /** The section is for a user message and the request has none. */
    public static final String REASON_NO_USER = "no-user-message";
    /** The combination of place and mode is not one the gateway offers (replacing a user message). */
    public static final String REASON_UNSUPPORTED = "unsupported";
    /** The section's text was blank. */
    public static final String REASON_EMPTY = "empty";
    /**
     * A later section replaced the system prompt and took this one's text with it. The section was applied for a moment and
     * is reported as skipped, and the bytes it used go back to the budget: it is not in the request.
     */
    public static final String REASON_REPLACED = "replaced";

    public PromptInjectionOutcome {
        reason = reason == null ? "" : reason;
    }

    public static PromptInjectionOutcome applied(PromptInjectionSection section) {
        return new PromptInjectionOutcome(section, true, "");
    }

    public static PromptInjectionOutcome skipped(PromptInjectionSection section, String reason) {
        return new PromptInjectionOutcome(section, false, reason);
    }
}
