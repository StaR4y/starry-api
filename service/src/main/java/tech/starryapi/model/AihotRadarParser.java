package tech.starryapi.model;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tech.starryapi.model.LmArenaRadarParser.EligibilityRules;
import tech.starryapi.model.ModelRankingDtos.RadarBenchmarkScore;
import tech.starryapi.model.ModelRankingDtos.RadarCriteria;
import tech.starryapi.model.ModelRankingDtos.RadarDimensionMeta;
import tech.starryapi.model.ModelRankingDtos.RadarDimensionScore;
import tech.starryapi.model.ModelRankingDtos.RadarModelEntry;
import tech.starryapi.model.ModelRankingDtos.RadarSnapshot;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 解析 AIHOT（https://aihot.news/leaderboard）大模型排行榜公开页面的结构化榜单数据，
 * 按「发布时间 + 能力」前提组装六维雷达快照（编程 / 科研 / 专业办公 / 知识问答 / 性价比 / 价格优势）。
 */
final class AihotRadarParser {

    static final String DEFAULT_TITLE = "AIHOT 大模型综合榜";
    static final String DEFAULT_SOURCE_URL = "https://aihot.news/leaderboard";

    private static final String STREAM_MARKER = "streamController.enqueue(\"";
    private static final String OVERALL_BOARD = "overall";
    private static final double DEFAULT_FX_RATE = 7.0;

    record DimensionSpec(String key, String label, String description, boolean capability) {
    }

    static final List<DimensionSpec> DIMENSIONS = List.of(
        new DimensionSpec("coding", "编程能力", "AIHOT 编程榜（权重 38%）", true),
        new DimensionSpec("reasoning", "科研推理", "AIHOT 科研榜（权重 19%）", true),
        new DimensionSpec("professional", "专业办公", "AIHOT 专业办公榜（权重 19%）", true),
        new DimensionSpec("knowledge", "知识问答", "AIHOT 知识问答榜（权重 14%）", true),
        new DimensionSpec("value", "性价比", "AIHOT 综合能力 × 官方报价指数", false),
        new DimensionSpec("price", "价格优势", "AIHOT 官方输入/输出综合单价指数", false)
    );

    private AihotRadarParser() {
    }

    static boolean isAihotLeaderboardUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("aihot.news/leaderboard");
    }

    static RadarSnapshot parseHtml(
        ObjectMapper objectMapper,
        byte[] content,
        int maxBytes,
        int maxModels,
        Instant fetchedAt,
        EligibilityRules rules
    ) {
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("AIHOT leaderboard payload is empty");
        }
        if (content.length > maxBytes) {
            throw new IllegalArgumentException("AIHOT leaderboard payload exceeds configured size limit");
        }

        String html = new String(content, StandardCharsets.UTF_8);
        String streamPayload = extractStreamPayload(objectMapper, html);
        Map<String, Object> leaderboardData = decodeLeaderboardData(objectMapper, streamPayload);
        return buildSnapshot(leaderboardData, maxModels, fetchedAt, rules);
    }

    private static String extractStreamPayload(ObjectMapper objectMapper, String html) {
        int markerPos = html.indexOf(STREAM_MARKER);
        if (markerPos < 0) {
            throw new IllegalArgumentException("AIHOT leaderboard HTML does not contain structured board data");
        }
        int startQuote = markerPos + STREAM_MARKER.length() - 1;
        int endQuote = findJsonStringEnd(html, startQuote);
        if (endQuote < 0) {
            throw new IllegalArgumentException("AIHOT leaderboard stream payload is truncated");
        }
        String literal = html.substring(startQuote, endQuote + 1);
        try {
            return objectMapper.readValue(literal, String.class);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Could not unescape AIHOT leaderboard payload", error);
        }
    }

    private static int findJsonStringEnd(String text, int startQuote) {
        boolean escaped = false;
        for (int i = startQuote + 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '"') {
                return i;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodeLeaderboardData(ObjectMapper objectMapper, String payload) {
        JsonNode arrayNode;
        try {
            arrayNode = objectMapper.readTree(payload);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Could not parse AIHOT turbo-stream JSON", error);
        }
        if (arrayNode == null || !arrayNode.isArray() || arrayNode.isEmpty()) {
            throw new IllegalArgumentException("AIHOT turbo-stream payload must be a non-empty JSON array");
        }

        TurboDecoder decoder = new TurboDecoder(arrayNode);
        Object rootObj = decoder.resolveIndex(0);
        if (!(rootObj instanceof Map<?, ?> rootMap)) {
            throw new IllegalArgumentException("AIHOT turbo-stream root is not an object");
        }
        Object loaderObj = rootMap.get("loaderData");
        if (!(loaderObj instanceof Map<?, ?> loaderMap)) {
            throw new IllegalArgumentException("AIHOT leaderboard payload is missing loaderData");
        }
        Object boardsObj = loaderMap.get("leaderboard-boards");
        if (!(boardsObj instanceof Map<?, ?> boardsMap)) {
            throw new IllegalArgumentException("AIHOT leaderboard payload is missing leaderboard-boards");
        }
        return (Map<String, Object>) boardsMap;
    }

    @SuppressWarnings("unchecked")
    private static RadarSnapshot buildSnapshot(
        Map<String, Object> leaderboardData,
        int maxModels,
        Instant fetchedAt,
        EligibilityRules rules
    ) {
        Map<String, Object> runMap = asMap(leaderboardData.get("run"));
        Map<String, Object> fxMap = asMap(runMap.get("fx"));
        double fxRate = asDouble(fxMap.get("rate"), DEFAULT_FX_RATE);
        if (fxRate <= 0.0) {
            fxRate = DEFAULT_FX_RATE;
        }
        LocalDate referenceDate = resolveReferenceDate(asString(runMap.get("generatedAt")), fetchedAt);

        Map<String, Object> modelsMap = asMap(leaderboardData.get("models"));
        List<Object> boardsList = asList(leaderboardData.get("boards"));
        if (boardsList.isEmpty()) {
            throw new IllegalArgumentException("AIHOT leaderboard contains no boards");
        }

        List<BoardEntry> overallEntries = List.of();
        Map<String, Map<String, BoardEntry>> subBoards = new HashMap<>();

        for (Object item : boardsList) {
            Map<String, Object> boardWrapper = asMap(item);
            Map<String, Object> boardMeta = asMap(boardWrapper.get("board"));
            String key = asString(boardMeta.get("key"));
            if (key.isBlank()) {
                continue;
            }
            List<BoardEntry> entries = parseBoardEntries(asList(boardWrapper.get("entries")));
            List<BoardEntry> filterEntries = parseBoardEntries(asList(boardWrapper.get("filterEntries")));
            if (OVERALL_BOARD.equals(key)) {
                overallEntries = entries;
            } else {
                Map<String, BoardEntry> bySlug = new LinkedHashMap<>();
                for (BoardEntry entry : entries) {
                    bySlug.putIfAbsent(entry.slug(), entry);
                }
                for (BoardEntry entry : filterEntries) {
                    bySlug.putIfAbsent(entry.slug(), entry);
                }
                subBoards.put(key, bySlug);
            }
        }

        if (overallEntries.isEmpty()) {
            throw new IllegalArgumentException("AIHOT overall leaderboard is empty");
        }

        int maxAgeDays = rules == null ? 180 : Math.max(0, rules.maxAgeDays());
        int minScore = rules == null ? 64 : normalizeScoreThreshold(rules.minElo(), 64);
        int minDimScore = rules == null ? 60 : normalizeScoreThreshold(rules.minDimensionElo(), 60);
        int minSources = rules == null ? 15 : normalizeSourceThreshold(rules.minVotes(), 15);
        boolean requireFull = rules == null || rules.requireFullDimensions();
        LocalDate minReleaseDate = maxAgeDays > 0 ? referenceDate.minusDays(maxAgeDays) : null;

        int limit = Math.max(6, maxModels);
        List<Candidate> cohort = new ArrayList<>();
        int candidateCount = overallEntries.size();

        for (BoardEntry overall : overallEntries) {
            Map<String, Object> info = asMap(modelsMap.get(overall.slug()));
            Map<String, Object> modelMeta = asMap(info.get("model"));
            Map<String, Object> priceMeta = asMap(info.get("price"));
            Map<String, Object> accessMeta = asMap(info.get("access"));

            String name = asString(modelMeta.get("name"));
            if (name.isBlank()) {
                name = overall.slug();
            }
            String provider = asString(modelMeta.get("provider"));
            if (provider.isBlank()) {
                provider = "Unknown";
            }
            LocalDate releaseDate = parseLocalDate(asString(modelMeta.get("releasedAt")));
            if (minReleaseDate != null && (releaseDate == null || releaseDate.isBefore(minReleaseDate))) {
                continue;
            }
            if (minScore > 0 && overall.score() + 1e-6 < minScore) {
                continue;
            }
            if (minSources > 0 && overall.sourceCount() < minSources) {
                continue;
            }

            Map<String, BoardEntry> dimEntries = new LinkedHashMap<>();
            double minCap = Double.POSITIVE_INFINITY;
            int capTested = 0;
            for (DimensionSpec spec : DIMENSIONS) {
                if (!spec.capability()) {
                    continue;
                }
                Map<String, BoardEntry> board = subBoards.get(spec.key());
                BoardEntry entry = board == null ? null : board.get(overall.slug());
                if (entry != null) {
                    dimEntries.put(spec.key(), entry);
                    capTested++;
                    if (entry.score() < minCap) {
                        minCap = entry.score();
                    }
                }
            }
            if (requireFull && capTested < 4) {
                continue;
            }
            if (minDimScore > 0 && (capTested == 0 || minCap + 1e-6 < minDimScore)) {
                continue;
            }

            PriceTriple price = resolvePriceUsd(priceMeta, fxRate);
            if (requireFull && price == null) {
                continue;
            }

            Double priceIndex = price == null ? null : EpochRadarParser.computePriceIndex(price.blendedUsd());
            Double valueIndex = priceIndex == null ? null : computeValueIndex(overall.score(), priceIndex);
            boolean openWeights = !asString(accessMeta.get("weightsUrl")).isBlank();

            cohort.add(new Candidate(
                overall,
                name,
                provider,
                releaseDate,
                openWeights ? "Open weights" : "Closed weights",
                dimEntries,
                price,
                priceIndex,
                valueIndex
            ));
            if (cohort.size() >= limit) {
                break;
            }
        }

        if (cohort.isEmpty()) {
            throw new IllegalArgumentException("No AIHOT models satisfy the configured eligibility criteria");
        }

        Map<String, List<Double>> scoresByDim = new HashMap<>();
        for (DimensionSpec spec : DIMENSIONS) {
            scoresByDim.put(spec.key(), new ArrayList<>());
        }
        List<Double> capAverages = new ArrayList<>();
        Double[] capAvgArr = new Double[cohort.size()];

        for (int i = 0; i < cohort.size(); i++) {
            Candidate c = cohort.get(i);
            double capSum = 0.0;
            int capCount = 0;
            for (DimensionSpec spec : DIMENSIONS) {
                Double val = dimensionScore(c, spec.key());
                if (val != null) {
                    scoresByDim.get(spec.key()).add(val);
                    if (spec.capability()) {
                        capSum += val;
                        capCount++;
                    }
                }
            }
            if (capCount > 0) {
                double avg = round1(capSum / capCount);
                capAvgArr[i] = avg;
                capAverages.add(avg);
            }
        }

        List<RadarDimensionMeta> dimMetas = new ArrayList<>(DIMENSIONS.size());
        for (DimensionSpec spec : DIMENSIONS) {
            List<Double> vals = scoresByDim.get(spec.key());
            double avg = vals.isEmpty()
                ? 0.0
                : round1(vals.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            dimMetas.add(new RadarDimensionMeta(spec.key(), spec.label(), spec.description(), avg, vals.size()));
        }

        List<Double> priceScores = scoresByDim.get("price");
        List<Double> valueScores = scoresByDim.get("value");

        List<RadarModelEntry> models = new ArrayList<>(cohort.size());
        for (int i = 0; i < cohort.size(); i++) {
            Candidate c = cohort.get(i);
            List<RadarDimensionScore> dims = new ArrayList<>(DIMENSIONS.size());
            int tested = 0;
            for (DimensionSpec spec : DIMENSIONS) {
                Double score = dimensionScore(c, spec.key());
                List<Double> allDimScores = scoresByDim.get(spec.key());
                if (score == null) {
                    dims.add(new RadarDimensionScore(spec.key(), null, null, allDimScores.size(), List.of()));
                } else {
                    tested++;
                    List<RadarBenchmarkScore> details = buildDimensionDetails(c, spec);
                    dims.add(new RadarDimensionScore(
                        spec.key(),
                        score,
                        competitionRank(allDimScores, score),
                        allDimScores.size(),
                        List.copyOf(details)
                    ));
                }
            }

            Double capAvg = capAvgArr[i];
            models.add(new RadarModelEntry(
                i + 1,
                c.overall().slug(),
                c.name(),
                c.provider(),
                round1(c.overall().score()),
                null,
                null,
                capAvg,
                capAvg == null ? null : competitionRank(capAverages, capAvg),
                c.releaseDate() == null ? null : c.releaseDate().toString(),
                c.accessibility(),
                c.overall().sourceCount(),
                tested,
                List.copyOf(dims),
                c.price() == null ? null : c.price().inputUsd(),
                c.price() == null ? null : c.price().outputUsd(),
                c.price() == null ? null : c.price().blendedUsd(),
                c.priceIndex(),
                c.priceIndex() == null ? null : competitionRank(priceScores, c.priceIndex()),
                c.valueIndex(),
                c.valueIndex() == null ? null : competitionRank(valueScores, c.valueIndex())
            ));
        }

        RadarCriteria criteria = new RadarCriteria(
            maxAgeDays,
            minReleaseDate == null ? null : minReleaseDate.toString(),
            minScore,
            minDimScore,
            minSources,
            requireFull,
            candidateCount,
            models.size()
        );

        return new RadarSnapshot(
            ModelRankingDtos.RADAR,
            DEFAULT_TITLE,
            DEFAULT_SOURCE_URL,
            fetchedAt,
            List.copyOf(dimMetas),
            List.copyOf(models),
            criteria
        );
    }

    private static List<RadarBenchmarkScore> buildDimensionDetails(Candidate c, DimensionSpec spec) {
        List<RadarBenchmarkScore> details = new ArrayList<>();
        if (spec.capability()) {
            BoardEntry entry = c.dimEntries().get(spec.key());
            if (entry != null) {
                details.add(new RadarBenchmarkScore("AIHOT 领域评分", round1(entry.score())));
                if (entry.sourceCount() > 0) {
                    details.add(new RadarBenchmarkScore("实测项数", entry.sourceCount()));
                }
                if (entry.coverage() > 0.0) {
                    details.add(new RadarBenchmarkScore("领域覆盖率", round1(entry.coverage() * 100.0)));
                }
            }
        } else if ("value".equals(spec.key())) {
            if (c.valueIndex() != null) {
                details.add(new RadarBenchmarkScore("性价比指数", c.valueIndex()));
            }
            details.add(new RadarBenchmarkScore("AIHOT 综合分", round1(c.overall().score())));
            if (c.price() != null) {
                details.add(new RadarBenchmarkScore("综合单价 ($/M)", c.price().blendedUsd()));
            }
        } else if ("price".equals(spec.key()) && c.price() != null) {
            details.add(new RadarBenchmarkScore("输入单价 ($/M)", c.price().inputUsd()));
            details.add(new RadarBenchmarkScore("输出单价 ($/M)", c.price().outputUsd()));
            details.add(new RadarBenchmarkScore("综合单价 ($/M)", c.price().blendedUsd()));
        }
        return details;
    }

    private static Double dimensionScore(Candidate c, String key) {
        if ("value".equals(key)) {
            return c.valueIndex();
        }
        if ("price".equals(key)) {
            return c.priceIndex();
        }
        BoardEntry entry = c.dimEntries().get(key);
        return entry == null ? null : round1(entry.score());
    }

    static double computeValueIndex(double overallScore, double priceIndex) {
        double capNorm = clamp((overallScore - 55.0) / 30.0 * 83.0 + 15.0, 10.0, 99.0);
        return round1(clamp(0.55 * capNorm + 0.45 * priceIndex, 10.0, 99.0));
    }

    private static PriceTriple resolvePriceUsd(Map<String, Object> priceMeta, double fxRate) {
        if (priceMeta.isEmpty()) {
            return null;
        }
        String currency = asString(priceMeta.get("currency")).toUpperCase(Locale.ROOT);
        Double inUsd = null;
        Double outUsd = null;
        if ("USD".equals(currency)) {
            inUsd = asNullableDouble(priceMeta.get("input"));
            outUsd = asNullableDouble(priceMeta.get("output"));
        }
        if (inUsd == null || outUsd == null) {
            Double inCny = asNullableDouble(priceMeta.get("inputCny"));
            Double outCny = asNullableDouble(priceMeta.get("outputCny"));
            if (inCny != null && outCny != null && fxRate > 0.0) {
                inUsd = inCny / fxRate;
                outUsd = outCny / fxRate;
            }
        }
        if (inUsd == null || outUsd == null || (inUsd <= 0.0 && outUsd <= 0.0)) {
            return null;
        }
        double inRounded = round2(inUsd);
        double outRounded = round2(outUsd);
        double blended = round2((3.0 * inUsd + outUsd) / 4.0);
        return new PriceTriple(inRounded, outRounded, blended);
    }

    private static List<BoardEntry> parseBoardEntries(List<Object> rawEntries) {
        List<BoardEntry> result = new ArrayList<>();
        for (Object item : rawEntries) {
            Map<String, Object> map = asMap(item);
            String slug = asString(map.get("slug"));
            Double score = asNullableDouble(map.get("score"));
            if (slug.isBlank() || score == null) {
                continue;
            }
            result.add(new BoardEntry(
                slug,
                (int) Math.round(asDouble(map.get("rank"), 0.0)),
                score,
                (int) Math.round(asDouble(map.get("sourceCount"), 0.0)),
                asDouble(map.get("coverage"), 0.0)
            ));
        }
        return result;
    }

    private static int normalizeScoreThreshold(int configured, int fallback) {
        if (configured <= 0) {
            return 0;
        }
        return configured > 200 ? fallback : configured;
    }

    private static int normalizeSourceThreshold(int configured, int fallback) {
        if (configured <= 0) {
            return 0;
        }
        return configured > 200 ? fallback : configured;
    }

    private static LocalDate resolveReferenceDate(String generatedAt, Instant fetchedAt) {
        LocalDate parsed = parseLocalDate(generatedAt);
        if (parsed != null) {
            return parsed;
        }
        Instant fallback = fetchedAt == null ? Instant.now() : fetchedAt;
        return LocalDate.ofInstant(fallback, ZoneOffset.UTC);
    }

    private static LocalDate parseLocalDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() >= 10) {
            trimmed = trimmed.substring(0, 10);
        }
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static int competitionRank(List<Double> scores, double target) {
        int higher = 0;
        for (double value : scores) {
            if (value > target + 1e-6) {
                higher++;
            }
        }
        return higher + 1;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object obj) {
        return obj instanceof List<?> list ? (List<Object>) list : List.of();
    }

    private static String asString(Object obj) {
        return obj == null ? "" : String.valueOf(obj).trim();
    }

    private static double asDouble(Object obj, double fallback) {
        Double parsed = asNullableDouble(obj);
        return parsed == null ? fallback : parsed;
    }

    private static Double asNullableDouble(Object obj) {
        if (obj instanceof Number num) {
            double val = num.doubleValue();
            return Double.isFinite(val) ? val : null;
        }
        if (obj instanceof String str && !str.isBlank()) {
            try {
                double val = Double.parseDouble(str.trim());
                return Double.isFinite(val) ? val : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static final class TurboDecoder {
        private final JsonNode array;
        private final Map<Integer, Object> memo = new HashMap<>();
        private final Set<Integer> visiting = new HashSet<>();

        private TurboDecoder(JsonNode array) {
            this.array = array;
        }

        private Object resolveIndex(int idx) {
            if (idx < 0 || idx >= array.size()) {
                return null;
            }
            if (memo.containsKey(idx)) {
                return memo.get(idx);
            }
            if (!visiting.add(idx)) {
                return null;
            }
            Object decoded = decodeNode(array.get(idx));
            visiting.remove(idx);
            memo.put(idx, decoded);
            return decoded;
        }

        private Object resolveValue(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            if (node.isIntegralNumber()) {
                int idx = node.asInt(-1);
                return idx < 0 ? null : resolveIndex(idx);
            }
            return decodeNode(node);
        }

        private Object decodeNode(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            if (node.isArray()) {
                List<Object> list = new ArrayList<>(node.size());
                for (JsonNode child : node) {
                    list.add(resolveValue(child));
                }
                return list;
            }
            if (node.isObject()) {
                Map<String, Object> map = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    String rawKey = entry.getKey();
                    String resolvedKey = rawKey;
                    if (rawKey.startsWith("_") && rawKey.length() > 1) {
                        try {
                            int keyIdx = Integer.parseInt(rawKey.substring(1));
                            if (keyIdx >= 0 && keyIdx < array.size()) {
                                resolvedKey = array.get(keyIdx).asString(rawKey);
                            }
                        } catch (NumberFormatException ignored) {
                            resolvedKey = rawKey;
                        }
                    }
                    map.put(resolvedKey, resolveValue(entry.getValue()));
                }
                return map;
            }
            if (node.isBoolean()) {
                return node.asBoolean();
            }
            if (node.isNumber()) {
                return node.doubleValue();
            }
            return node.asString("");
        }
    }

    private record BoardEntry(
        String slug,
        int rank,
        double score,
        int sourceCount,
        double coverage
    ) {
    }

    private record PriceTriple(
        double inputUsd,
        double outputUsd,
        double blendedUsd
    ) {
    }

    private record Candidate(
        BoardEntry overall,
        String name,
        String provider,
        LocalDate releaseDate,
        String accessibility,
        Map<String, BoardEntry> dimEntries,
        PriceTriple price,
        Double priceIndex,
        Double valueIndex
    ) {
    }
}
