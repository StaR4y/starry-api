package example.plugin;

import org.pf4j.PluginWrapper;
import tech.starryapi.plugin.sdk.PluginContext;
import tech.starryapi.plugin.sdk.StarryPlugin;

public final class FixturePlugin extends StarryPlugin {
    private static final String GENERATION = java.util.UUID.randomUUID().toString();
    private boolean failStop;
    private tech.starryapi.proxy.PluginEgress egress;
    static { System.setProperty("starry.plugin.fixture.loaded", "true"); }
    public FixturePlugin(PluginWrapper wrapper) {
        super(wrapper);
        if (Boolean.getBoolean("starry.plugin.fixture.constructorThrows")) throw new IllegalArgumentException("private-constructor-value");
    }
    @Override public void start() {
        String config = context().configJson();
        failStop = config.contains("stopFail");
        if (config.contains("sendWhenStopped")) egress = context().service(tech.starryapi.proxy.PluginEgress.class);
        if (config.contains("overflow")) overflow(0);
        if (config.contains("blockStart")) awaitRelease();
        if (config.contains("sleepStart")) sleep(60_000);
        if (config.contains("stubbornTask")) {
            context().tasks().schedule("stubborn", java.time.Duration.ZERO, () -> {
                awaitRelease();
                ((java.util.concurrent.CountDownLatch) System.getProperties().get("starry.plugin.fixture.exited")).countDown();
            });
        }
        if (config.contains("closeFail")) context().manage(() -> { throw new IllegalStateException("private-close-value"); });
        if (config.contains("managed")) {
            var task = context().tasks().schedule("pending", java.time.Duration.ofDays(1), () -> {});
            context().manage(() -> {
                int closed = Integer.parseInt(System.getProperty("starry.plugin.fixture.closed", "0"));
                System.setProperty("starry.plugin.fixture.closed", Integer.toString(closed + 1));
                System.setProperty("starry.plugin.fixture.taskDisposed", Boolean.toString(task.isDisposed()));
            });
        }
        if (config.contains("startThrows")) throw new IllegalArgumentException("private-start-value");
        if (context().configJson().contains("fail")) throw new AssertionError("test failure");
        context().log(PluginContext.Level.INFO, "fixture start");
    }
    @Override public void stop() {
        context().log(PluginContext.Level.INFO, "fixture stop");
        if (egress != null) {
            // What a plugin does with a token it has just got and must not lose.
            var answer = egress.exchange(new tech.starryapi.proxy.PluginEgressRequest(null, null, "POST",
                java.net.URI.create("https://accounts.example.test/token"), null, null)).blockLast();
            System.setProperty("starry.plugin.fixture.sent", String.valueOf(answer));
        }
        if (failStop && !Boolean.getBoolean("starry.plugin.fixture.recovered")) throw new IllegalStateException("private-stop-value");
    }
    @Override public String debug(String command, String input) {
        if (command.equals("fail")) throw new IllegalStateException("secret debug input: " + input);
        if (command.equals("overflow")) return overflow(0);
        if (command.equals("pretend")) {
            throw new tech.starryapi.common.ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "ADMIN_UNAUTHORIZED", "private-pretence");
        }
        if (command.equals("generation")) return "{\"generation\":\"" + GENERATION + "\"}";
        if (command.equals("hold")) { awaitRelease(); return "{}"; }
        if (command.equals("sleep")) { sleep(Long.parseLong(input)); return "{}"; }
        if (command.equals("unknown")) throw new UnsupportedOperationException("private-command");
        return context().configJson();
    }

    /** Slow, and gives up when it is interrupted. */
    private static void sleep(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException interrupted) { throw new IllegalStateException("private-interrupted-value"); }
    }

    private static String overflow(int depth) { return overflow(depth + 1) + depth; }

    private static void awaitRelease() {
        var entered = (java.util.concurrent.CountDownLatch) System.getProperties().get("starry.plugin.fixture.entered");
        var release = (java.util.concurrent.CountDownLatch) System.getProperties().get("starry.plugin.fixture.release");
        entered.countDown();
        // Deliberately non-cooperative code exercises the host's timeout boundary.
        while (release.getCount() > 0) {
            try { release.await(); } catch (InterruptedException ignored) { }
        }
    }
}
