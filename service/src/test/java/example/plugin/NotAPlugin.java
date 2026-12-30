package example.plugin;

/** A class a package can name as its Plugin-Class without it being a plugin. */
public final class NotAPlugin {
    static { System.setProperty("starry.plugin.fixture.loaded", "true"); }
}
