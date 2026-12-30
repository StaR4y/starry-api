package tech.starryapi.plugin;

/** A call of a plugin that the host API refuses before it does anything, with the code the audit and the log name it by. */
final class PluginRefusal extends IllegalStateException {
    static final String REVOKED = "PLUGIN_REVOKED";
    private final String code;

    PluginRefusal(String code, String message) {
        super(message);
        this.code = code;
    }

    String code() { return code; }

    static PluginRefusal revoked() { return new PluginRefusal(REVOKED, "Plugin context has been revoked"); }
}
