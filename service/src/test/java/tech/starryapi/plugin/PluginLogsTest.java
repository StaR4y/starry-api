package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;

import java.util.AbstractMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tech.starryapi.plugin.sdk.PluginContext.Level;

class PluginLogsTest {
    private final PluginLogs logs = new PluginLogs();

    private List<PluginDtos.Log> all() { return logs.list("", 0); }
    private PluginDtos.Log last() { return all().getLast(); }

    // ---- one form for every entry ----

    @Test void aLineOfThePluginIsAnEntryLikeAnyOther() {
        logs.add("one", Level.WARN, "  something happened \n second line ");
        var entry = last();
        assertThat(entry.pluginId()).isEqualTo("one");
        assertThat(entry.level()).isEqualTo("WARN");
        assertThat(entry.source()).isEqualTo("PLUGIN");
        assertThat(entry.event()).isEqualTo("MESSAGE");
        assertThat(entry.message()).as("one line").isEqualTo("something happened   second line");
        assertThat(entry.fields()).isEmpty();
        assertThat(entry.error()).isNull();
    }

    /** What plugins that were built before the structured methods write: {@code CODE rest}. */
    @Test void aLeadingEventCodeOfAPlainLineBecomesTheEvent() {
        var expected = new LinkedHashMap<String, List<String>>();
        expected.put("SYNC_FAILED upstream is down", List.of("SYNC_FAILED", "upstream is down"));
        expected.put("SYNC_DONE", List.of("SYNC_DONE", ""));
        expected.put("WARNING disk is almost full", List.of("MESSAGE", "WARNING disk is almost full"));
        expected.put("Sync_failed because", List.of("MESSAGE", "Sync_failed because"));
        expected.put("SYNC_FAILED: upstream", List.of("MESSAGE", "SYNC_FAILED: upstream"));
        expected.put("_X y", List.of("MESSAGE", "_X y"));
        expected.put("", List.of("MESSAGE", ""));
        expected.forEach((line, parts) -> {
            logs.add("one", Level.INFO, line);
            assertThat(List.of(last().event(), last().message())).as(line).isEqualTo(parts);
        });
        logs.add("one", null, null);
        assertThat(last().level()).isEqualTo("INFO");
        assertThat(last().message()).isEmpty();
    }

    @Test void anEventIsACodeWhateverThePluginPasses() {
        var expected = new LinkedHashMap<String, String>();
        expected.put("sync failed", "SYNC_FAILED");
        expected.put(" --sync.failed!-- ", "SYNC_FAILED");
        expected.put("404 answer", "E_404_ANSWER");
        expected.put("同步失败", "MESSAGE");
        expected.put("", "MESSAGE");
        expected.put(null, "MESSAGE");
        expected.put("x".repeat(100), "X".repeat(64));
        expected.forEach((given, code) -> {
            logs.plugin("one", Level.INFO, given, "text", Map.of(), null);
            assertThat(last().event()).as(String.valueOf(given)).isEqualTo(code);
        });
    }

    @Test void fieldsHaveNamesThatCanBeReadAndValuesOfALimitedLength() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("count", 3);
        fields.put("the name", "with space");
        fields.put("9lives", "no name");
        fields.put("空", "no name");
        fields.put("nothing", null);
        fields.put("long", "y".repeat(5000));
        fields.put("broken", new Object() { @Override public String toString() { throw new IllegalStateException("private-value"); } });
        logs.plugin("one", Level.INFO, "E", "", fields, null);
        assertThat(last().fields()).containsOnlyKeys("count", "the_name", "long", "broken")
            .containsEntry("count", "3").containsEntry("the_name", "with space").containsEntry("broken", "(IllegalStateException)");
        assertThat(last().fields().get("long")).hasSize(300);

        var many = new LinkedHashMap<String, Object>();
        for (int i = 0; i < 100; i++) many.put("f" + i, i);
        logs.plugin("one", Level.INFO, "E", "", many, null);
        assertThat(last().fields()).hasSize(16).containsKey("f0").doesNotContainKey("f16");
    }

    /** {@code Map.of} has another order in every run of the service. */
    @Test void fieldsAreInTheOrderOfTheMapOrByNameWhenItHasNone() {
        logs.host("one", Level.INFO, "STARTED", "", Map.of("version", "1", "duration_ms", 3, "trigger", "api", "sha256", "a"));
        assertThat(last().fields().keySet()).containsExactly("duration_ms", "sha256", "trigger", "version");
        var chosen = new LinkedHashMap<String, Object>();
        chosen.put("operation", "x"); chosen.put("duration_ms", 1); chosen.put("code", "y");
        logs.host("one", Level.INFO, "STARTED", "", chosen);
        assertThat(last().fields().keySet()).containsExactly("operation", "duration_ms", "code");
    }

    /** A map is the plugin's own object: one that fails while it is read must not fail the plugin's call, nor lose the entry. */
    @Test void aMapThatFailsWhileItIsReadLosesOnlyItsRest() {
        logs.plugin("one", Level.INFO, "E", "text", new AbstractMap<String, Object>() {
            @Override public Set<Entry<String, Object>> entrySet() {
                return new java.util.AbstractSet<>() {
                    @Override public int size() { return 2; }
                    @Override public Iterator<Entry<String, Object>> iterator() {
                        return new Iterator<>() {
                            private boolean first = true;
                            @Override public boolean hasNext() { return true; }
                            @Override public Entry<String, Object> next() {
                                if (!first) throw new java.util.ConcurrentModificationException("private-value");
                                first = false;
                                return Map.entry("a", 1);
                            }
                        };
                    }
                };
            }
        }, null);
        assertThat(last().fields()).containsEntry("a", "1").containsEntry("fields_error", "ConcurrentModificationException");
        assertThat(all().toString()).doesNotContain("private-value");
    }

    /** Two collections that contain each other have no end when they are asked for their text. */
    @Test void aValueWithoutAnEndIsAnEntryToo() {
        var one = new java.util.ArrayList<Object>(); var other = new java.util.ArrayList<Object>();
        one.add(other); other.add(one);
        logs.plugin("one", Level.INFO, "E", "text", Map.of("value", one, "count", 1), null);
        assertThat(last().fields()).containsEntry("value", "(StackOverflowError)").containsEntry("count", "1");
    }

    /** What the host wraps around an exception of a plugin's is the host's own business. */
    @Test void anExceptionThatThePluginThrewIsShownAsItself() {
        logs.failure("one", "DEBUG_FAILED", new PluginThrown(new IllegalStateException("private-value")));
        assertThat(last().error().type()).isEqualTo("java.lang.IllegalStateException");
        assertThat(last().error().causes()).isEmpty();
        assertThat(all().toString()).doesNotContain("private-value", "PluginThrown");
    }

    /** The page knows an event by another name than the entry does: it sends the codes of the names that fit what was typed. */
    @Test void anEntryIsFoundByItsTextOrByItsEvent() {
        logs.host("one", Level.INFO, "STARTED", "", Map.of());
        logs.add("one", Level.INFO, "it has started");
        logs.host("two", Level.WARN, "STOP_FAILED", "", Map.of());
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "it has", Set.of("STOP_FAILED"), Set.of(), 500))).extracting(PluginDtos.Log::event)
            .containsExactly("MESSAGE", "STOP_FAILED");
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "", Set.of("STARTED"), Set.of(), 500))).as("not everything, when there is no text")
            .extracting(PluginDtos.Log::event).containsExactly("STARTED");
        assertThat(logs.list(new PluginLogs.Query("one", 0, 0, Level.WARN, null, "", Set.of("STOP_FAILED"), Set.of(), 500))).as("the other filters hold").isEmpty();
    }

    @Test void anErrorIsItsTypesAndFramesAndNeverWhatItSays() {
        var root = new IllegalArgumentException("private-root");
        var failure = new IllegalStateException("private-outer", new RuntimeException("private-middle", root));
        logs.plugin("one", Level.ERROR, "SYNC_FAILED", "the sync failed", Map.of("n", 1), failure);
        var error = last().error();
        assertThat(error.type()).isEqualTo("java.lang.IllegalStateException");
        assertThat(error.causes()).containsExactly("java.lang.RuntimeException", "java.lang.IllegalArgumentException");
        assertThat(error.frames().getFirst()).startsWith("at tech.starryapi.plugin.PluginLogsTest.");
        assertThat(error.frames()).contains("caused by java.lang.IllegalArgumentException").hasSizeLessThanOrEqualTo(12 + 1 + 6);
        assertThat(all().toString()).doesNotContain("private-");
    }

    @Test void anExceptionThatIsItsOwnCauseOrFailsWhenAskedIsStillAnEntry() {
        var first = new RuntimeException("a");
        var second = new RuntimeException("b", first);
        first.initCause(second);
        logs.failure("one", "LOOP", first);
        assertThat(last().error().causes()).hasSizeLessThanOrEqualTo(4);

        logs.failure("one", "HOSTILE", new RuntimeException() {
            @Override public StackTraceElement[] getStackTrace() { throw new IllegalStateException("private-value"); }
        });
        assertThat(last().event()).isEqualTo("HOSTILE");
        assertThat(last().error().frames()).containsExactly("(IllegalStateException)");
    }

    // ---- what must not be in it ----

    @Test void credentialsAreHiddenInTheMessageAndInTheFields() {
        logs.plugin("one", Level.INFO, "LOGIN", "Authorization: Bearer abc.def.ghi and password=hunter22", Map.of(
            "token", "abc", "api_key", "short", "note", "secret=zzzzzz", "status", "200", "mail", "a@b.c"), null);
        assertThat(last().message()).isEqualTo("Authorization: Bearer [REDACTED] and password=[REDACTED]");
        assertThat(last().fields()).containsEntry("token", "[REDACTED]").containsEntry("api_key", "[REDACTED]")
            .containsEntry("note", "secret=[REDACTED]").containsEntry("status", "200").containsEntry("mail", "a@b.c");
    }

    @Test void anEntryHasALimitedLength() {
        logs.add("one", Level.INFO, "x".repeat(9999));
        assertThat(last().message()).hasSize(2000);
        logs.add("one", Level.INFO, "x".repeat(1999) + "😀😀");
        assertThat(last().message()).as("no half of a character").isEqualTo("x".repeat(1999));
    }

    /** Text that was cut in the middle of an emoji is common, and one such line must not make the whole list unreadable. */
    @Test void halfACharacterDoesNotBreakTheAnswer() {
        char half = 0xD83D;
        logs.add("one", Level.INFO, "cut " + half);
        logs.plugin("one", Level.INFO, "E", half + " cut", Map.of("f", "" + half), null);
        String json = tech.starryapi.config.JacksonConfig.newMapper().writeValueAsString(all());
        assertThat(json).contains("\"cut").doesNotContain("" + half, "ud83d", "uD83D");
        logs.add("one", Level.INFO, "whole 😀");
        assertThat(last().message()).isEqualTo("whole 😀");
    }

    // ---- one line of name=value in the server log ----

    @Test void theServerLogHasEveryEntryInOneForm() {
        assertThat(PluginLogs.line("one", PluginLogs.Source.PLUGIN, "SYNC_DONE", "", Map.of(), null))
            .isEqualTo("plugin=one source=PLUGIN event=SYNC_DONE");
        assertThat(PluginLogs.line("", PluginLogs.Source.HOST, "AUDIT_WRITE_FAILED", "", Map.of("rows", "3"), null))
            .isEqualTo("source=HOST event=AUDIT_WRITE_FAILED rows=3");
        var fields = new LinkedHashMap<String, String>();
        fields.put("target", "GET https://a.test");
        fields.put("empty", "");
        fields.put("q", "say \"hi\" \\ ok=1");
        assertThat(PluginLogs.line("one", PluginLogs.Source.API, "EGRESS", "a text", fields,
            new PluginDtos.LogError("a.B", List.of("c.D", "e.F"), List.of("at x", "at y"))))
            .isEqualTo("plugin=one source=API event=EGRESS msg=\"a text\" target=\"GET https://a.test\" empty=\"\" "
                + "q=\"say \\\"hi\\\" \\\\ ok=1\" error=a.B causes=\"c.D < e.F\" at=\"at x < at y\"");
    }

    // ---- reading ----

    @Test void readersGetWhatIsNewAndWhatTheyAskFor() {
        logs.add("one", Level.DEBUG, "first");
        logs.add("two", Level.INFO, "second");
        logs.host("one", Level.WARN, "STOP_FAILED", "", Map.of("operation", "STOP"));
        logs.api("one", Level.ERROR, "EGRESS", Map.of("target", "GET https://Example.test"), new IllegalStateException());

        assertThat(logs.list("one", 0)).extracting(PluginDtos.Log::event).containsExactly("MESSAGE", "STOP_FAILED", "EGRESS");
        long known = logs.list("one", 0).getFirst().sequence();
        assertThat(logs.list("", known)).extracting(PluginDtos.Log::message).startsWith("second").hasSize(3);
        assertThat(logs.list("", last().sequence())).isEmpty();

        assertThat(logs.list(query(Level.WARN, null, ""))).extracting(PluginDtos.Log::level).containsExactly("WARN", "ERROR");
        assertThat(logs.list(query(null, PluginLogs.Source.PLUGIN, ""))).hasSize(2);
        assertThat(logs.list(query(null, null, "EXAMPLE.TEST"))).as("a field, in any case").extracting(PluginDtos.Log::event).containsExactly("EGRESS");
        assertThat(logs.list(query(null, null, "operation=stop"))).extracting(PluginDtos.Log::event).containsExactly("STOP_FAILED");
        assertThat(logs.list(query(null, null, "illegalstate"))).as("an error").hasSize(1);
        assertThat(logs.list(query(null, null, "two"))).as("the plugin").hasSize(1);
        assertThat(logs.list(query(null, null, "nowhere"))).isEmpty();
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "", Set.of(), Set.of(), 2))).as("the newest").extracting(PluginDtos.Log::event)
            .containsExactly("STOP_FAILED", "EGRESS");
    }

    /** A page that asks every few seconds gets everything that was written meanwhile, however much that is, in the order it came. */
    @Test void whoAsksForWhatFollowsMissesNothing() {
        logs.add("one", Level.INFO, "known");
        long known = last().sequence();
        for (int i = 0; i < 1200; i++) logs.add(i % 2 == 0 ? "one" : "two", Level.INFO, "entry " + i);
        var got = new java.util.ArrayList<PluginDtos.Log>();
        for (var next = logs.list("", known); !next.isEmpty(); next = logs.list("", got.getLast().sequence())) {
            assertThat(next).hasSizeLessThanOrEqualTo(500);
            got.addAll(next);
        }
        assertThat(got).extracting(PluginDtos.Log::message).containsExactlyElementsOf(IntStream.range(0, 1200).mapToObj(i -> "entry " + i).toList());
    }

    @Test void whatWasWrittenBeforeAnEntryIsReadBackwards() {
        for (int i = 0; i < 1200; i++) logs.add(i % 2 == 0 ? "one" : "two", Level.INFO, "entry " + i);
        var newest = logs.list("", 0);
        assertThat(newest).hasSize(500);
        var older = logs.list(before(newest.getFirst().sequence(), 500));
        assertThat(older).extracting(PluginDtos.Log::message).startsWith("entry 200").endsWith("entry 699").hasSize(500);
        assertThat(logs.list(before(older.getFirst().sequence(), 500))).extracting(PluginDtos.Log::message).startsWith("entry 0").endsWith("entry 199").hasSize(200);
        assertThat(logs.list(before(logs.list(before(older.getFirst().sequence(), 500)).getFirst().sequence(), 500))).isEmpty();
        assertThat(logs.list(new PluginLogs.Query("", known("entry 1000"), known("entry 1003"), null, null, "", Set.of(), Set.of(), 500)))
            .as("both bounds").extracting(PluginDtos.Log::message).containsExactly("entry 1001", "entry 1002");
    }

    private static PluginLogs.Query before(long sequence, int limit) {
        return new PluginLogs.Query("", 0, sequence, null, null, "", Set.of(), Set.of(), limit);
    }

    private long known(String message) {
        return logs.list("", 0).stream().filter(entry -> entry.message().equals(message)).findFirst().orElseThrow().sequence();
    }

    /** "已超时" is what the page calls an outcome, and in the entry it is a code. */
    @Test void aCallIsFoundByHowItEnded() {
        logs.api("one", Level.DEBUG, "EGRESS", Map.of("outcome", "SUCCEEDED"), null);
        logs.api("one", Level.WARN, "EGRESS", Map.of("outcome", "TIMEOUT"), null);
        logs.api("one", Level.WARN, "HTTP_REQUEST", Map.of("outcome", "DENIED"), null);
        logs.host("one", Level.WARN, "STOP_FAILED", "", Map.of("outcome", "TIMEOUT"));
        logs.host("one", Level.INFO, "STOPPED", "", Map.of());
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "nowhere", Set.of(), Set.of("TIMEOUT", "DENIED"), 500)))
            .extracting(PluginDtos.Log::event).as("calls only").containsExactly("EGRESS", "HTTP_REQUEST");
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "", Set.of("STOPPED"), Set.of("DENIED"), 500)))
            .extracting(PluginDtos.Log::event).containsExactly("HTTP_REQUEST", "STOPPED");
    }

    private static PluginLogs.Query query(Level level, PluginLogs.Source source, String text) {
        return new PluginLogs.Query("", 0, 0, level, source, text, Set.of(), Set.of(), 500);
    }

    /** A console that is open across a restart asks for what came after the last entry it has. */
    @Test void theNumbersGoOnGrowingAfterARestart() throws Exception {
        logs.add("one", Level.INFO, "before");
        long before = last().sequence();
        Thread.sleep(5);
        var restarted = new PluginLogs();
        restarted.add("one", Level.INFO, "after");
        assertThat(restarted.list("", before)).extracting(PluginDtos.Log::message).containsExactly("after");
        assertThat(last().sequence()).as("a number JavaScript keeps exactly").isLessThan(1L << 53);
    }

    // ---- the memory ----

    @Test void theMemoryAndAnAnswerAreLimited() {
        for (int i = 0; i < 2500; i++) logs.add("one", Level.DEBUG, "entry " + i);
        assertThat(all()).hasSize(500);
        assertThat(last().message()).isEqualTo("entry 2499");
        assertThat(IntStream.range(0, 10).mapToLong(i -> all().get(i).sequence()).boxed().toList()).isSorted();
        assertThat(logs.list(new PluginLogs.Query("", 0, 0, null, null, "", Set.of(), Set.of(), 100_000))).hasSize(500);
        assertThat(logs.list("", last().sequence() - 1)).hasSize(1);
    }

    @Test void aPluginThatWritesWithoutEndPushesOutItsOwnLinesOnly() {
        logs.add("quiet", Level.INFO, "still here");
        logs.host("noisy", Level.ERROR, "STOP_FAILED", "", Map.of());
        for (int i = 0; i < 10_000; i++) logs.add("noisy", Level.INFO, "entry " + i);
        assertThat(logs.list("quiet", 0)).extracting(PluginDtos.Log::message).containsExactly("still here");
        assertThat(logs.list(new PluginLogs.Query("noisy", 0, 0, null, PluginLogs.Source.HOST, "", Set.of(), Set.of(), 500)))
            .as("nor what the host says about it").extracting(PluginDtos.Log::event).containsExactly("STOP_FAILED");
    }
}
