package tech.starryapi.plugin;

import java.time.Instant;

/**
 * A row of {@code plugin_audit}: one call at the host's API boundary, or several identical ones counted together. What it is
 * made from can come from outside (a path, a file name, a plugin's id in a URL), so every text is cleaned and cut to its column
 * here, and a row can always be written.
 *
 * <p>It never carries a query, a header, a body, a configuration or a credential: {@code target} is a path without its query, or
 * a host without its path.
 */
record PluginAuditEntry(Source source, String callId, String pluginId, String actor, String actorName, String clientAddress,
                        Action action, String operation, String target, Outcome outcome, Integer status, String errorCode,
                        String detail, long calls, long durationMs, long maxDurationMs, Instant firstAt, Instant at) {

    /** Which side of the boundary the caller is on. */
    enum Source { MANAGEMENT, PLUGIN }

    /**
     * REQUESTED is written before a call that changes something runs, so that a call whose result is missing still shows. DENIED
     * is a call the host refused (401, 403, 429, or a rule of the plugin API).
     */
    enum Outcome { REQUESTED, SUCCEEDED, DENIED, FAILED, TIMEOUT, CANCELLED }

    enum Action {
        // The plugin management API.
        VIEW_PLUGINS, SEND_CODE, DEVELOPER_MODE_ON, DEVELOPER_MODE_OFF, INSTALL, START, STOP, RELOAD, REMOVE, UNKNOWN,
        READ_CONFIG, CONFIGURE, DEBUG, VIEW_AUDIT, VIEW_LOGS, VIEW_SETTINGS, SAVE_SETTINGS, MODULE_RPC,
        // The host API, called by a plugin.
        HTTP_REQUEST, HTTP_STREAM, EGRESS, SERVICE, REGISTER_UPSTREAM, UNREGISTER_UPSTREAM, REGISTER_INJECTION,
        UNREGISTER_INJECTION
    }

    PluginAuditEntry {
        pluginId = fit(pluginId, 80);
        actor = fit(actor, 100);
        actorName = fit(actorName, 100);
        clientAddress = fit(clientAddress, 128);
        operation = fit(operation, 200);
        target = fit(target, 500);
        errorCode = fit(errorCode, 100);
        detail = fit(detail, 2000);
        calls = Math.max(1, calls);
        durationMs = Math.max(0, durationMs);
        maxDurationMs = Math.max(0, maxDurationMs);
        at = at == null ? Instant.now() : at;
        firstAt = firstAt == null ? at : firstAt;
    }

    /** The same call without its id, so that identical ones can be counted together. */
    PluginAuditEntry countable() {
        return new PluginAuditEntry(source, null, pluginId, actor, actorName, clientAddress, action, operation, target, outcome, status,
            errorCode, detail, calls, durationMs, maxDurationMs, firstAt, at);
    }

    private static String fit(String value, int length) {
        String clean = PluginLogText.clean(value);
        if (clean.length() <= length) return clean;
        // Not in the middle of a surrogate pair: half of one is no text the database takes.
        int end = Character.isHighSurrogate(clean.charAt(length - 1)) ? length - 1 : length;
        return clean.substring(0, end);
    }
}
