package example.plugin;

import org.pf4j.PluginWrapper;
import tech.starryapi.plugin.sdk.StarryPlugin;

/** A plugin that starts and stops, and has no commands. */
public final class SilentPlugin extends StarryPlugin {
    public SilentPlugin(PluginWrapper wrapper) { super(wrapper); }
}
