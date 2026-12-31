package tech.starryapi.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import tech.starryapi.common.ApiException;
import tech.starryapi.model.ModelRankingDtos.RadarSnapshot;
import tech.starryapi.model.ModelRankingDtos.RankingSnapshot;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class ModelRankingServiceTest {

    @TempDir
    Path tempDirectory;

    @Test
    void loadsBundledSnapshotsWhenCacheIsEmpty() {
        ModelRankingService service = service(WebClient.builder().build(), false);

        RankingSnapshot program = service.snapshot(ModelRankingDtos.PROGRAM_BENCH);
        RankingSnapshot frontier = service.snapshot(ModelRankingDtos.FRONTIER_BENCH);
        RadarSnapshot radar = service.radarSnapshot();

        assertThat(program.title()).contains("ProgramBench");
        assertThat(program.entries()).isNotEmpty().hasSizeLessThanOrEqualTo(12);
        assertThat(program.entries().get(0).model()).isNotBlank();
        assertThat(frontier.title()).contains("Terminal-Bench");
        assertThat(frontier.entries()).isNotEmpty();
        assertThat(radar.benchmark()).isEqualTo(ModelRankingDtos.RADAR);
        assertThat(radar.title()).contains("AIHOT");
        assertThat(radar.dimensions()).hasSize(6);
        assertThat(radar.criteria()).isNotNull();
        assertThat(radar.criteria().maxAgeDays()).isEqualTo(180);
        assertThat(radar.criteria().minElo()).isEqualTo(64);
        assertThat(radar.criteria().minDimensionElo()).isEqualTo(60);
        assertThat(radar.criteria().minVotes()).isEqualTo(15);
        assertThat(radar.criteria().requireFullDimensions()).isTrue();
        assertThat(radar.models()).hasSizeGreaterThanOrEqualTo(30);
        assertThat(radar.models().get(0).model()).isEqualTo("Claude Opus 5.6");
        assertThat(radar.models()).anySatisfy(m -> assertThat(m.model()).contains("DeepSeek V4.1"));
        assertThat(radar.models()).allSatisfy(m -> {
            assertThat(m.releaseDate()).isNotBlank();
            assertThat(m.eci()).isGreaterThanOrEqualTo(64.0);
            assertThat(m.benchmarkCount()).isGreaterThanOrEqualTo(15);
            assertThat(m.testedDimensions()).isEqualTo(6);
        });
        assertThat(radar.models().stream().filter(m -> m.priceIndex() != null && m.valueIndex() != null).count())
            .isEqualTo(radar.models().size());
        assertThat(service.isDue(ModelRankingDtos.PROGRAM_BENCH)).isTrue();
        assertThat(service.isRadarDue()).isTrue();
    }

    @Test
    void rejectsUnknownBenchmarks() {
        ModelRankingService service = service(WebClient.builder().build(), false);

        assertThatThrownBy(() -> service.snapshot("unknown"))
            .isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.getCode()).isEqualTo("MODEL_RANKING_NOT_FOUND")
            );
    }

    @Test
    void refreshesFromRemoteAndPersistsCache() throws Exception {
        String payload = """
            {
              "title": "Remote ProgramBench",
              "sourceUrl": "https://example.test/program",
              "entries": [
                {"rank": 2, "model": "Beta", "organization": "Org", "agent": "agent", "score": 8.5},
                {"rank": 1, "model": "Alpha", "organization": "Org", "agent": "agent", "score": 12.0, "secondaryScore": 3.5}
              ]
            }
            """;
        ModelRankingService service = service(remoteClient(payload), true);

        RankingSnapshot snapshot = service.refreshOne(ModelRankingDtos.PROGRAM_BENCH).block();

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.title()).isEqualTo("Remote ProgramBench");
        assertThat(snapshot.entries()).extracting(ModelRankingDtos.RankingEntry::model)
            .containsExactly("Alpha", "Beta");
        assertThat(snapshot.entries().get(0).secondaryScore()).isEqualTo(3.5);
        assertThat(snapshot.fetchedAt()).isNotNull();
        assertThat(service.snapshot(ModelRankingDtos.PROGRAM_BENCH).title()).isEqualTo("Remote ProgramBench");
        assertThat(Files.exists(tempDirectory.resolve("programbench.json"))).isTrue();
        assertThat(service.isDue(ModelRankingDtos.PROGRAM_BENCH)).isFalse();

        ModelRankingService reloaded = service(WebClient.builder().build(), false);
        assertThat(reloaded.snapshot(ModelRankingDtos.PROGRAM_BENCH).title()).isEqualTo("Remote ProgramBench");
        assertThat(reloaded.isDue(ModelRankingDtos.PROGRAM_BENCH)).isFalse();
    }

    @Test
    void refreshesRadarFromEpochZipAndPersistsCache() throws Exception {
        byte[] zipBytes = buildEpochZip();
        ModelRankingService service = service(remoteBytesClient(zipBytes), true);

        RadarSnapshot snapshot = service.refreshRadar().block();

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.benchmark()).isEqualTo(ModelRankingDtos.RADAR);
        assertThat(snapshot.dimensions()).hasSize(6);
        assertThat(snapshot.models()).extracting(ModelRankingDtos.RadarModelEntry::model)
            .containsExactly("Gemini 4 Neon", "GLM-5.4");
        assertThat(snapshot.models().get(0).rank()).isEqualTo(1);
        assertThat(snapshot.models().get(0).testedDimensions()).isEqualTo(6);
        assertThat(snapshot.models().get(0).organization()).isEqualTo("Google DeepMind");
        assertThat(snapshot.models().get(1).testedDimensions()).isEqualTo(3);
        assertThat(snapshot.models().get(1).dimensions().stream()
            .filter(d -> "coding".equals(d.key())).findFirst().orElseThrow().score()).isNull();
        assertThat(Files.exists(tempDirectory.resolve("radar.json"))).isTrue();
        assertThat(service.isRadarDue()).isFalse();

        ModelRankingService reloaded = service(WebClient.builder().build(), false);
        assertThat(reloaded.radarSnapshot().models()).extracting(ModelRankingDtos.RadarModelEntry::model)
            .containsExactly("Gemini 4 Neon", "GLM-5.4");
        assertThat(reloaded.isRadarDue()).isFalse();
    }

    @Test
    void refreshesRadarFromAihotLeaderboardHtmlWithEligibilityGates() throws Exception {
        ModelRankingProperties props = properties(true);
        props.setRadarUrl("https://aihot.news/leaderboard");

        // 构造精简版 React Router turbo-stream HTML：
        // - claude-opus-5-6 (2026-12-21, USD $4/$20, score 79.1, 34测) -> 入榜
        // - deepseek-v4-1 (2026-12-14, CNY ¥1/¥4 @ 6.6665 -> USD $0.15/$0.60, score 68.8, 24测) -> 入榜且性价比第1
        // - legacy-old (2026-04-01, 超180天) -> 淘汰
        // - low-sources (2026-12-10, 仅8测 < 15) -> 淘汰
        String turboArrayJson = """
            [
              {"_1":2},
              "loaderData",
              {"_3":4},
              "leaderboard-boards",
              {"_5":6,"_7":8,"_9":10},
              "run",
              {"_11":12,"_13":14},
              "models",
              {"_15":16,"_17":18,"_19":20,"_21":22},
              "boards",
              [23,24,25,26,27],
              "generatedAt",
              "2026-12-31T18:06:42.508Z",
              "fx",
              {"_28":29},
              "claude-opus-5-6",
              {"_30":31,"_32":33,"_34":35},
              "deepseek-v4-1",
              {"_30":36,"_32":37,"_34":38},
              "legacy-old",
              {"_30":39,"_32":33,"_34":35},
              "low-sources",
              {"_30":40,"_32":33,"_34":35},
              {"_41":42,"_43":44,"_45":46},
              {"_41":47,"_43":48,"_45":46},
              {"_41":49,"_43":50,"_45":46},
              {"_41":51,"_43":52,"_45":46},
              {"_41":53,"_43":54,"_45":46},
              "rate",
              6.6665,
              "model",
              {"_55":56,"_57":58,"_59":60},
              "price",
              {"_61":62,"_63":64,"_65":66},
              "access",
              {"_67":-5},
              {"_55":68,"_57":69,"_59":70},
              {"_61":71,"_72":73,"_74":75},
              {"_67":76},
              {"_55":77,"_57":58,"_59":78},
              {"_55":79,"_57":58,"_59":80},
              "board",
              {"_81":82},
              "entries",
              [83,84,85,86],
              "filterEntries",
              [],
              {"_81":87},
              [88,89,85,86],
              {"_81":90},
              [91,92,85,86],
              {"_81":93},
              [94,95,85,86],
              {"_81":96},
              [97,98,85,86],
              "name",
              "Claude Opus 5.6",
              "provider",
              "Anthropic",
              "releasedAt",
              "2026-12-21",
              "currency",
              "USD",
              "input",
              4,
              "output",
              20,
              "weightsUrl",
              "DeepSeek V4.1 Flash 1214",
              "DeepSeek",
              "2026-12-14",
              "CNY",
              "inputCny",
              1,
              "outputCny",
              4,
              "https://huggingface.co/deepseek-ai/deepseek",
              "Legacy Old Model",
              "2026-04-01",
              "Low Sources Model",
              "2026-12-10",
              "key",
              "overall",
              {"_99":15,"_100":101,"_102":103,"_104":105},
              {"_99":17,"_100":106,"_102":107,"_104":108},
              {"_99":19,"_100":109,"_102":103,"_104":105},
              {"_99":21,"_100":110,"_102":111,"_104":108},
              "coding",
              {"_99":15,"_100":112,"_102":113,"_104":114},
              {"_99":17,"_100":115,"_102":116,"_104":108},
              "reasoning",
              {"_99":15,"_100":117,"_102":113,"_104":114},
              {"_99":17,"_100":118,"_102":116,"_104":108},
              "professional",
              {"_99":15,"_100":119,"_102":113,"_104":114},
              {"_99":17,"_100":120,"_102":116,"_104":108},
              "knowledge",
              {"_99":15,"_100":121,"_102":113,"_104":114},
              {"_99":17,"_100":122,"_102":116,"_104":108},
              "slug",
              "score",
              79.1,
              "sourceCount",
              34,
              "coverage",
              0.92,
              68.8,
              24,
              0.69,
              75.0,
              72.0,
              8,
              80.2,
              9,
              1.0,
              69.1,
              6,
              76.8,
              68.6,
              74.6,
              68.8,
              84.4,
              68.0
            ]
            """.replace("\n", "").replace("  ", "");
        String escaped = mapper().writeValueAsString(turboArrayJson);
        String html = "<html><body><script>window.__reactRouterContext.streamController.enqueue("
            + escaped + ");</script></body></html>";

        ModelRankingService service = new ModelRankingService(
            remoteClient(html),
            mapper(),
            props
        );

        RadarSnapshot snapshot = service.refreshRadar().block();

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.title()).contains("AIHOT");
        assertThat(snapshot.dimensions()).hasSize(6);
        assertThat(snapshot.models()).extracting(ModelRankingDtos.RadarModelEntry::model)
            .containsExactly("Claude Opus 5.6", "DeepSeek V4.1 Flash 1214");
        assertThat(snapshot.models().get(0).releaseDate()).isEqualTo("2026-12-21");
        assertThat(snapshot.models().get(0).accessibility()).isEqualTo("Closed weights");
        assertThat(snapshot.models().get(1).organization()).isEqualTo("DeepSeek");
        assertThat(snapshot.models().get(1).accessibility()).isEqualTo("Open weights");
        assertThat(snapshot.models().get(1).inputPricePerMTok()).isEqualTo(0.15);
        assertThat(snapshot.models().get(1).outputPricePerMTok()).isEqualTo(0.6);
        assertThat(snapshot.models().get(1).valueRank()).isEqualTo(1);
        assertThat(snapshot.criteria()).isNotNull();
        assertThat(snapshot.criteria().candidateCount()).isEqualTo(4);
        assertThat(snapshot.criteria().qualifiedCount()).isEqualTo(2);
    }

    @Test
    void refreshesRadarFromLmArenaDatasetCategoriesWithEligibilityGates() {
        ModelRankingProperties props = properties(true);
        props.setRadarUrl("https://datasets-server.huggingface.co/filter?dataset=lmarena-ai/leaderboard-dataset&config=text&split=latest");
        props.setRadarMetadataUrl("https://openrouter.test/api/v1/models");
        props.setRadarMinElo(1470);
        props.setRadarMinDimensionElo(1440);
        props.setRadarMinVotes(3000);
        ExchangeFunction exchange = request -> {
            String url = request.url().toString();
            if (url.contains("openrouter.test")) {
                // GPT-6.3 Astra: 2026-12-11 (pass), Gemini 4 Carbon: 2026-11-10 (pass),
                // Legacy Pro: 2026-02-04 (too old -> excluded), Low Votes: 2026-12-10 (too few votes -> excluded),
                // Weak Dim: 2026-12-10 (min dim < 1440 -> excluded), Low Elo: 2026-12-10 (Elo < 1470 -> excluded),
                // Partial Model: 2026-12-10 (missing chinese -> excluded), Unknown Date: not listed (-> excluded)
                String openRouterBody = """
                    {"data":[
                      {"id":"openai/gpt-6.3-astra","created":1796947200,"pricing":{"prompt":"0.000008","completion":"0.00004"}},
                      {"id":"google/gemini-4-carbon","created":1794268800,"pricing":{"prompt":"0.000004","completion":"0.00002"}},
                      {"id":"anthropic/legacy-pro","created":1770163200,"pricing":{"prompt":"0.000005","completion":"0.000025"}},
                      {"id":"vendor/low-votes-model","created":1796860800,"pricing":{"prompt":"0.000002","completion":"0.00001"}},
                      {"id":"vendor/weak-dim-model","created":1796860800,"pricing":{"prompt":"0.000002","completion":"0.00001"}},
                      {"id":"vendor/low-elo-model","created":1796860800,"pricing":{"prompt":"0.000002","completion":"0.00001"}},
                      {"id":"vendor/partial-model","created":1796860800,"pricing":{"prompt":"0.000002","completion":"0.00001"}}
                    ]}
                    """;
                return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).body(openRouterBody).build());
            }
            String body = url.contains("chinese")
                ? """
                  {"rows":[
                    {"row":{"model_name":"Gemini 4 Carbon (High)","organization":"google","license":"Proprietary","rating":1616.0,"rating_lower":1608.0,"rating_upper":1624.0,"vote_count":3200,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"GPT-6.3 Astra (Max)","organization":"openai","license":"Proprietary","rating":1584.0,"rating_lower":1574.0,"rating_upper":1594.0,"vote_count":1500,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Legacy Pro","organization":"anthropic","license":"Proprietary","rating":1510.0,"rating_lower":1504.0,"rating_upper":1516.0,"vote_count":10000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Low Votes Model","organization":"vendor","license":"Proprietary","rating":1505.0,"rating_lower":1490.0,"rating_upper":1520.0,"vote_count":500,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Weak Dim Model","organization":"vendor","license":"Proprietary","rating":1420.0,"rating_lower":1410.0,"rating_upper":1430.0,"vote_count":6000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Low Elo Model","organization":"vendor","license":"Proprietary","rating":1465.0,"rating_lower":1455.0,"rating_upper":1475.0,"vote_count":6000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Unknown Date Model","organization":"vendor","license":"Proprietary","rating":1500.0,"rating_lower":1490.0,"rating_upper":1510.0,"vote_count":6000,"leaderboard_publish_date":"2026-12-28"}}
                  ]}
                  """
                : """
                  {"rows":[
                    {"row":{"model_name":"GPT-6.3 Astra (Max)","organization":"openai","license":"Proprietary","rating":1546.8,"rating_lower":1537.0,"rating_upper":1556.6,"vote_count":5463,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"GPT-6.3 Astra (High)","organization":"openai","license":"Proprietary","rating":1520.0,"rating_lower":1510.0,"rating_upper":1530.0,"vote_count":4100,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Gemini 4 Carbon (High)","organization":"google","license":"Proprietary","rating":1541.5,"rating_lower":1535.3,"rating_upper":1547.6,"vote_count":15338,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Legacy Pro","organization":"anthropic","license":"Proprietary","rating":1502.0,"rating_lower":1498.0,"rating_upper":1506.0,"vote_count":83000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Low Votes Model","organization":"vendor","license":"Proprietary","rating":1495.0,"rating_lower":1480.0,"rating_upper":1510.0,"vote_count":1200,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Weak Dim Model","organization":"vendor","license":"Proprietary","rating":1490.0,"rating_lower":1484.0,"rating_upper":1496.0,"vote_count":12000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Partial Model","organization":"vendor","license":"Proprietary","rating":1488.0,"rating_lower":1480.0,"rating_upper":1496.0,"vote_count":9000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Unknown Date Model","organization":"vendor","license":"Proprietary","rating":1485.0,"rating_lower":1480.0,"rating_upper":1490.0,"vote_count":15000,"leaderboard_publish_date":"2026-12-28"}},
                    {"row":{"model_name":"Low Elo Model","organization":"vendor","license":"Proprietary","rating":1462.0,"rating_lower":1456.0,"rating_upper":1468.0,"vote_count":18000,"leaderboard_publish_date":"2026-12-28"}}
                  ]}
                  """;
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).body(body).build());
        };
        ModelRankingService service = new ModelRankingService(
            WebClient.builder().exchangeFunction(exchange).build(),
            mapper(),
            props
        );

        RadarSnapshot snapshot = service.refreshRadar().block();

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.title()).contains("LMArena");
        assertThat(snapshot.dimensions()).hasSize(6);
        // 去重 + 发布时间(近180天) + 能力(Elo>=1470 / 单维>=1440 / 票数>=3000 / 6/6全维) 过滤后仅保留合格模型
        assertThat(snapshot.models()).extracting(ModelRankingDtos.RadarModelEntry::model)
            .containsExactly("GPT-6.3 Astra (Max)", "Gemini 4 Carbon (High)");
        assertThat(snapshot.models().get(0).organization()).isEqualTo("OpenAI");
        assertThat(snapshot.models().get(0).releaseDate()).isEqualTo("2026-12-11");
        assertThat(snapshot.models().get(0).priceIndex()).isNotNull();
        assertThat(snapshot.models().get(0).valueIndex()).isNotNull();
        assertThat(snapshot.models().get(1).releaseDate()).isEqualTo("2026-11-10");
        assertThat(snapshot.models().get(1).dimensions().stream()
            .filter(d -> "chinese".equals(d.key())).findFirst().orElseThrow().score()).isEqualTo(1616.0);
        assertThat(snapshot.criteria()).isNotNull();
        assertThat(snapshot.criteria().minReleaseDate()).isEqualTo("2026-07-01");
        assertThat(snapshot.criteria().candidateCount()).isEqualTo(8);
        assertThat(snapshot.criteria().qualifiedCount()).isEqualTo(2);
    }

    @Test
    void rejectsOversizedRadarPayload() {
        ModelRankingProperties properties = properties(false);
        ModelRankingService service = new ModelRankingService(
            WebClient.builder().build(),
            mapper(),
            properties
        );
        properties.setRadarMaxBytes(16);

        assertThatThrownBy(() -> service.parseRadar("01234567890123456789".getBytes(StandardCharsets.UTF_8), Instant.now()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("size limit");
    }

    @Test
    void keepsStoredSnapshotWhenRemoteRefreshFails() {
        ModelRankingService service = service(
            remoteClient(HttpStatus.BAD_GATEWAY, "upstream unavailable"),
            true
        );
        String bundledTitle = service.snapshot(ModelRankingDtos.PROGRAM_BENCH).title();

        assertThatThrownBy(() -> service.refreshOne(ModelRankingDtos.PROGRAM_BENCH).block())
            .isInstanceOf(RuntimeException.class);
        assertThat(service.snapshot(ModelRankingDtos.PROGRAM_BENCH).title()).isEqualTo(bundledTitle);
    }

    @Test
    void parsesOnlyUsableEntriesAndCapsLength() {
        ModelRankingProperties properties = properties(false);
        properties.setMaxEntries(2);
        ModelRankingService service = new ModelRankingService(
            WebClient.builder().build(),
            mapper(),
            properties
        );
        byte[] payload = """
            {
              "title": "Capped",
              "entries": [
                {"rank": 3, "model": "Third", "organization": "A", "agent": "x", "score": 1},
                {"rank": 1, "model": "First", "organization": "A", "agent": "x", "score": 9},
                {"model": "MissingRank", "score": 8},
                {"rank": 2, "model": "Second", "organization": "A", "agent": "x", "score": 7}
              ]
            }
            """.getBytes(StandardCharsets.UTF_8);

        RankingSnapshot snapshot = service.parse(ModelRankingDtos.FRONTIER_BENCH, payload, Instant.parse("2026-09-08T00:00:00Z"));

        assertThat(snapshot.entries()).extracting(ModelRankingDtos.RankingEntry::model)
            .containsExactly("First", "Second");
        assertThat(snapshot.fetchedAt()).isEqualTo(Instant.parse("2026-09-08T00:00:00Z"));
    }

    @Test
    void adminSettingsExposeBundledSnapshots() {
        ModelRankingService service = service(WebClient.builder().build(), false);
        ModelRankingDtos.RankingSettingsResponse settings = service.adminSettings();

        assertThat(settings.enabled()).isTrue();
        assertThat(settings.remoteRefreshEnabled()).isFalse();
        assertThat(settings.maxEntries()).isEqualTo(12);
        assertThat(settings.radarUrl()).isEqualTo("https://ranking.test/radar.zip");
        assertThat(settings.radarMaxAgeDays()).isEqualTo(180);
        assertThat(settings.radarMinElo()).isEqualTo(64);
        assertThat(settings.radarMinDimensionElo()).isEqualTo(60);
        assertThat(settings.radarMinVotes()).isEqualTo(15);
        assertThat(settings.radarRequireFullDimensions()).isTrue();
        assertThat(settings.benchmarks()).extracting(ModelRankingDtos.BenchmarkStatus::benchmark)
            .containsExactly(ModelRankingDtos.PROGRAM_BENCH, ModelRankingDtos.RADAR, ModelRankingDtos.FRONTIER_BENCH);
        assertThat(settings.benchmarks().get(0).entryCount()).isPositive();
        assertThat(settings.benchmarks().get(1).entryCount()).isPositive();
        assertThat(settings.benchmarks().get(0).due()).isTrue();
    }

    @Test
    void updateSettingsRejectsInvalidSourceUrl() {
        ModelRankingService service = service(WebClient.builder().build(), true);

        assertThatThrownBy(() -> service.updateSettings(new ModelRankingDtos.UpdateRankingSettingsRequest(
            null,
            null,
            null,
            "ftp://example.test/ranking.json",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null
        )).block())
            .isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.getCode()).isEqualTo("MODEL_RANKING_URL_INVALID")
            );
    }

    @Test
    void updateSettingsRejectsOutOfRangeRadarCriteria() {
        ModelRankingService service = service(WebClient.builder().build(), true);

        assertThatThrownBy(() -> service.updateSettings(new ModelRankingDtos.UpdateRankingSettingsRequest(
            null, null, null, null, null, null, 999, null, null, null, null, null
        )).block())
            .isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.getCode()).isEqualTo("MODEL_RANKING_RADAR_CRITERIA_INVALID")
            );
    }

    @Test
    void updateSettingsOverridesUrlsAndEntryLimit() {
        ModelRankingService service = service(WebClient.builder().build(), true);

        ModelRankingDtos.RankingSettingsResponse settings = service.updateSettings(
            new ModelRankingDtos.UpdateRankingSettingsRequest(
                false,
                false,
                8,
                "https://ranking.example/program.json",
                "https://ranking.example/frontier.json",
                "https://ranking.example/radar.zip",
                90,
                1485,
                1460,
                5000,
                false,
                null
            )
        ).block();

        assertThat(settings).isNotNull();
        assertThat(settings.enabled()).isFalse();
        assertThat(settings.remoteRefreshEnabled()).isFalse();
        assertThat(settings.maxEntries()).isEqualTo(8);
        assertThat(settings.programbenchUrl()).isEqualTo("https://ranking.example/program.json");
        assertThat(settings.frontierbenchUrl()).isEqualTo("https://ranking.example/frontier.json");
        assertThat(settings.radarUrl()).isEqualTo("https://ranking.example/radar.zip");
        assertThat(settings.radarMaxAgeDays()).isEqualTo(90);
        assertThat(settings.radarMinElo()).isEqualTo(1485);
        assertThat(settings.radarMinDimensionElo()).isEqualTo(1460);
        assertThat(settings.radarMinVotes()).isEqualTo(5000);
        assertThat(settings.radarRequireFullDimensions()).isFalse();
    }

    @Test
    void refreshNowFetchesEvenWhenAutoSyncIsDisabled() throws Exception {
        String boardPayload = """
            {
              "title": "Forced ProgramBench",
              "sourceUrl": "https://example.test/program",
              "entries": [
                {"rank": 1, "model": "Alpha", "organization": "Org", "agent": "agent", "score": 9.0}
              ]
            }
            """;
        byte[] zipBytes = buildEpochZip();
        ExchangeFunction exchange = request -> {
            if (request.url().toString().contains("radar")) {
                return reactor.core.publisher.Mono.just(
                    ClientResponse.create(HttpStatus.OK)
                        .body(reactor.core.publisher.Flux.just(
                            new org.springframework.core.io.buffer.DefaultDataBufferFactory().wrap(zipBytes)
                        ))
                        .build()
                );
            }
            return reactor.core.publisher.Mono.just(
                ClientResponse.create(HttpStatus.OK).body(boardPayload).build()
            );
        };
        ModelRankingService service = service(WebClient.builder().exchangeFunction(exchange).build(), false);

        ModelRankingDtos.RankingSettingsResponse settings = service.refreshNow().block();

        assertThat(settings).isNotNull();
        assertThat(settings.lastError()).isNull();
        assertThat(service.snapshot(ModelRankingDtos.PROGRAM_BENCH).title()).isEqualTo("Forced ProgramBench");
        assertThat(service.snapshot(ModelRankingDtos.FRONTIER_BENCH).title()).isEqualTo("Forced ProgramBench");
        assertThat(service.radarSnapshot().models()).hasSize(2);
    }

    @Test
    void disablingRankingHidesPublicSnapshots() {
        ModelRankingService service = service(WebClient.builder().build(), true);
        service.updateSettings(new ModelRankingDtos.UpdateRankingSettingsRequest(
            false, null, null, null, null, null, null, null, null, null, null, null
        )).block();

        assertThat(service.enabled()).isFalse();
        assertThatThrownBy(() -> service.snapshot(ModelRankingDtos.PROGRAM_BENCH))
            .isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.getCode()).isEqualTo("MODEL_RANKING_DISABLED")
            );
        assertThatThrownBy(service::radarSnapshot)
            .isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.getCode()).isEqualTo("MODEL_RANKING_DISABLED")
            );
    }

    private ModelRankingService service(WebClient webClient, boolean remoteEnabled) {
        return new ModelRankingService(
            webClient,
            mapper(),
            properties(remoteEnabled)
        );
    }

    private static ObjectMapper mapper() {
        return JsonMapper.builder().build();
    }

    private ModelRankingProperties properties(boolean remoteEnabled) {
        ModelRankingProperties properties = new ModelRankingProperties();
        properties.setCacheDir(tempDirectory.toString());
        properties.setRemoteRefreshEnabled(remoteEnabled);
        properties.setProgrambenchUrl("https://ranking.test/programbench.json");
        properties.setFrontierbenchUrl("https://ranking.test/frontierbench.json");
        properties.setRadarUrl("https://ranking.test/radar.zip");
        return properties;
    }

    private WebClient remoteClient(String body) {
        return remoteClient(HttpStatus.OK, body);
    }

    private WebClient remoteClient(HttpStatus status, String body) {
        ExchangeFunction exchange = request -> reactor.core.publisher.Mono.just(
            ClientResponse.create(status).body(body).build()
        );
        return WebClient.builder().exchangeFunction(exchange).build();
    }

    private WebClient remoteBytesClient(byte[] body) {
        ExchangeFunction exchange = request -> reactor.core.publisher.Mono.just(
            ClientResponse.create(HttpStatus.OK)
                .body(reactor.core.publisher.Flux.just(
                    new org.springframework.core.io.buffer.DefaultDataBufferFactory().wrap(body)
                ))
                .build()
        );
        return WebClient.builder().exchangeFunction(exchange).build();
    }

    private static byte[] buildEpochZip() throws Exception {
        String eciCsv = """
            Model,Display name,eci,eci_ci_low,eci_ci_high,date,Organization,Country (of organization),Model accessibility,Accessibility group,model_versions
            Gemini 4 Neon,Gemini 4 Neon,171.15,169.2,173.1,2026-11-18,"Google DeepMind,Google",USA,API access,Closed weights,
            GLM-5.4,GLM-5.4,157.48,155.1,159.9,2026-12-02,Z.ai (Zhipu AI),China,Open weights (unrestricted),Open weights,
            """;
        String ediCsv = """
            benchmark_name,is_anchor,benchmark_release_date,edi,estimated_slope_scaled
            FrontierMath-Tiers-1-3-v2-Private,False,2026-06-12,155.0,0.12
            MirrorCode,False,2026-06-26,162.0,0.10
            ARC-AGI-2,False,2025-03-24,158.0,0.11
            GPQA diamond,False,2023-11-20,133.8,0.12
            APEX-Agents,False,2026-01-15,156.0,0.10
            SimpleQA Verified,False,2025-09-09,154.0,0.09
            """;
        String procCsv = """
            model_id,benchmark_id,performance,benchmark,benchmark_release_date,model,model_version,Model,date,source
            m1,b1,0.96,FrontierMath-Tiers-1-3-v2-Private,2026-06-12,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m1,b2,0.62,MirrorCode,2026-06-26,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m1,b3,0.95,ARC-AGI-2,2025-03-24,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m1,b4,0.99,GPQA diamond,2023-11-20,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m1,b5,0.89,APEX-Agents,2026-01-15,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m1,b6,0.75,SimpleQA Verified,2025-09-09,Gemini 4 Neon,,Gemini 4 Neon,2026-11-18,
            m2,b1,0.71,FrontierMath-Tiers-1-3-v2-Private,2026-06-12,GLM-5.4,,GLM-5.4,2026-12-02,
            m2,b4,0.91,GPQA diamond,2023-11-20,GLM-5.4,,GLM-5.4,2026-12-02,
            m2,b5,0.73,APEX-Agents,2026-01-15,GLM-5.4,,GLM-5.4,2026-12-02,
            """;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            writeZipEntry(zos, "epoch_capabilities_index/eci_scores.csv", eciCsv);
            writeZipEntry(zos, "epoch_capabilities_index/edi_scores.csv", ediCsv);
            writeZipEntry(zos, "epoch_capabilities_index/processed_data_for_eci.csv", procCsv);
        }
        return out.toByteArray();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
