package tech.starryapi.model;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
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
 * 解析官方 LMArena (Chatbot Arena) HuggingFace Datasets-Server 分类榜单，结合 OpenRouter 公开目录的
 * 真实发布日期与官方报价，按「发布时间 + 能力」双前提组装六维能力雷达快照。
 */
final class LmArenaRadarParser {

    static final String DEFAULT_TITLE = "LMArena 官方六维能力榜";
    static final String DEFAULT_SOURCE_URL = "https://lmarena.ai/leaderboard";
    static final String OVERALL_CATEGORY = "overall";

    record CategorySpec(String key, String label, String description) {
    }

    record EligibilityRules(
        int maxAgeDays,
        int minElo,
        int minDimensionElo,
        int minVotes,
        boolean requireFullDimensions
    ) {
        static EligibilityRules defaults() {
            return new EligibilityRules(180, 1470, 1440, 3000, true);
        }
    }

    record ModelMetadata(
        LocalDate releaseDate,
        Double inputPricePerMTok,
        Double outputPricePerMTok
    ) {
    }

    record MetadataCatalog(
        Map<String, ModelMetadata> exactBySlug,
        Map<String, ModelMetadata> strippedBySlug
    ) {
        static MetadataCatalog empty() {
            return new MetadataCatalog(Map.of(), Map.of());
        }

        ModelMetadata resolve(String modelName) {
            String base = baseModelKey(modelName);
            if (base.isEmpty()) {
                return null;
            }
            String slug = SLUG_SEP.matcher(base).replaceAll("-");
            String noDate = DATE_SUFFIX.matcher(slug).replaceFirst("");
            String noPreview = PREVIEW_SUFFIX.matcher(slug).replaceFirst("");
            String noDateNoPreview = PREVIEW_SUFFIX.matcher(noDate).replaceFirst("");
            List<String> candidates = List.of(
                slug,
                slug.replace('.', '-'),
                noPreview,
                noPreview.replace('.', '-'),
                noDate,
                noDate.replace('.', '-'),
                noDateNoPreview,
                noDateNoPreview.replace('.', '-')
            );
            for (String candidate : candidates) {
                ModelMetadata found = exactBySlug.get(candidate);
                if (found != null) {
                    return found;
                }
            }
            for (String candidate : candidates) {
                ModelMetadata found = strippedBySlug.get(candidate);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
    }

    static final List<CategorySpec> CATEGORIES = List.of(
        new CategorySpec("coding", "代码编程", "LMArena Coding Elo"),
        new CategorySpec("math", "数学推演", "LMArena Math Elo"),
        new CategorySpec("hard_prompts", "高难推理", "LMArena Hard Prompts Elo"),
        new CategorySpec("instruction_following", "指令遵循", "LMArena Instruction Following Elo"),
        new CategorySpec("creative_writing", "创意写作", "LMArena Creative Writing Elo"),
        new CategorySpec("chinese", "中文能力", "LMArena Chinese Elo")
    );

    private static final Pattern VARIANT_SUFFIX = Pattern.compile("\\s*\\([^)]*\\)\\s*$");
    private static final Pattern SLUG_SEP = Pattern.compile("[\\s_]+");
    private static final Pattern DATE_SUFFIX = Pattern.compile("-(?:20\\d{6}|\\d{4})$");
    private static final Pattern PREVIEW_SUFFIX = Pattern.compile("-preview$");

    private LmArenaRadarParser() {
    }

    static boolean isLmArenaDatasetUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("datasets-server.huggingface.co")
            && lower.contains("lmarena-ai/leaderboard-dataset");
    }

    static MetadataCatalog parseOpenRouterMetadata(ObjectMapper objectMapper, byte[] content) {
        if (content == null || content.length == 0) {
            return MetadataCatalog.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(content);
            JsonNode data = root == null ? null : root.get("data");
            if (data == null || !data.isArray()) {
                return MetadataCatalog.empty();
            }
            Map<String, ModelMetadata> exact = new LinkedHashMap<>();
            Map<String, ModelMetadata> stripped = new LinkedHashMap<>();
            for (JsonNode item : data) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String id = text(item.get("id")).toLowerCase(Locale.ROOT);
                if (id.isBlank()
                    || id.startsWith("~")
                    || id.contains(":batch")
                    || id.contains(":tee")
                    || id.contains(":free")) {
                    continue;
                }
                int slash = id.indexOf('/');
                String slug = slash >= 0 ? id.substring(slash + 1) : id;
                if (slug.isBlank()) {
                    continue;
                }
                LocalDate releaseDate = null;
                if (item.path("created").isNumber()) {
                    long epochSeconds = item.get("created").asLong(0L);
                    if (epochSeconds > 0L) {
                        releaseDate = LocalDate.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
                    }
                }
                Double inputPrice = parsePricePerMTok(item.path("pricing").get("prompt"));
                Double outputPrice = parsePricePerMTok(item.path("pricing").get("completion"));
                if (releaseDate == null && inputPrice == null && outputPrice == null) {
                    continue;
                }
                ModelMetadata meta = new ModelMetadata(releaseDate, inputPrice, outputPrice);
                exact.putIfAbsent(slug, meta);

                String baseSlug = DATE_SUFFIX.matcher(slug).replaceFirst("");
                if (!baseSlug.equals(slug)) {
                    ModelMetadata previous = stripped.get(baseSlug);
                    if (previous == null
                        || (releaseDate != null && (previous.releaseDate() == null
                            || releaseDate.isBefore(previous.releaseDate())))) {
                        stripped.put(baseSlug, meta);
                    }
                }
            }
            return new MetadataCatalog(Map.copyOf(exact), Map.copyOf(stripped));
        } catch (JacksonException error) {
            return MetadataCatalog.empty();
        }
    }

    static MetadataCatalog mergeWithSnapshotFallback(MetadataCatalog primary, RadarSnapshot fallbackSnapshot) {
        Map<String, ModelMetadata> exact = new LinkedHashMap<>();
        Map<String, ModelMetadata> stripped = new LinkedHashMap<>();
        if (primary != null) {
            exact.putAll(primary.exactBySlug());
            stripped.putAll(primary.strippedBySlug());
        }
        if (fallbackSnapshot != null && fallbackSnapshot.models() != null) {
            for (RadarModelEntry entry : fallbackSnapshot.models()) {
                String base = baseModelKey(entry.model());
                if (base.isEmpty()) {
                    continue;
                }
                String slug = SLUG_SEP.matcher(base).replaceAll("-");
                LocalDate releaseDate = parseLocalDate(entry.releaseDate());
                if (releaseDate == null && entry.inputPricePerMTok() == null && entry.outputPricePerMTok() == null) {
                    continue;
                }
                exact.putIfAbsent(slug, new ModelMetadata(
                    releaseDate,
                    entry.inputPricePerMTok(),
                    entry.outputPricePerMTok()
                ));
            }
        }
        return new MetadataCatalog(Map.copyOf(exact), Map.copyOf(stripped));
    }

    static RadarSnapshot parseCategoryPayloads(
        ObjectMapper objectMapper,
        Map<String, byte[]> payloadsByCategory,
        int maxModels,
        Instant fetchedAt
    ) {
        return parseCategoryPayloads(
            objectMapper,
            payloadsByCategory,
            maxModels,
            fetchedAt,
            EligibilityRules.defaults(),
            MetadataCatalog.empty()
        );
    }

    static RadarSnapshot parseCategoryPayloads(
        ObjectMapper objectMapper,
        Map<String, byte[]> payloadsByCategory,
        int maxModels,
        Instant fetchedAt,
        EligibilityRules rules,
        MetadataCatalog metadataCatalog
    ) {
        if (payloadsByCategory == null || !payloadsByCategory.containsKey(OVERALL_CATEGORY)) {
            throw new IllegalArgumentException("LMArena payload is missing overall leaderboard");
        }
        List<ArenaRow> overallRows = parseRows(objectMapper, payloadsByCategory.get(OVERALL_CATEGORY));
        if (overallRows.isEmpty()) {
            throw new IllegalArgumentException("LMArena overall leaderboard is empty");
        }

        EligibilityRules effectiveRules = rules == null ? EligibilityRules.defaults() : rules;
        MetadataCatalog metadata = metadataCatalog == null ? MetadataCatalog.empty() : metadataCatalog;

        Map<String, Map<String, ArenaRow>> categoryMaps = new HashMap<>();
        for (CategorySpec spec : CATEGORIES) {
            byte[] raw = payloadsByCategory.get(spec.key());
            Map<String, ArenaRow> byModel = new HashMap<>();
            if (raw != null && raw.length > 0) {
                for (ArenaRow row : parseRows(objectMapper, raw)) {
                    byModel.putIfAbsent(row.modelName(), row);
                }
            }
            categoryMaps.put(spec.key(), byModel);
        }

        LocalDate referenceDate = resolveReferenceDate(overallRows, fetchedAt);
        LocalDate minReleaseDate = effectiveRules.maxAgeDays() > 0
            ? referenceDate.minusDays(effectiveRules.maxAgeDays())
            : null;

        // 按官方总榜顺序去重同一底层模型的不同思考档位，再严格校验「发布时间 + 能力」双前提
        List<QualifiedCandidate> cohort = new ArrayList<>();
        Set<String> seenBases = new LinkedHashSet<>();
        int candidateCount = 0;
        int limit = Math.max(6, maxModels);

        for (ArenaRow row : overallRows) {
            String base = baseModelKey(row.modelName());
            if (!seenBases.add(base)) {
                continue;
            }
            candidateCount++;

            ModelMetadata resolvedMeta = metadata.resolve(row.modelName());
            LocalDate releaseDate = resolvedMeta == null ? null : resolvedMeta.releaseDate();
            if (!passesEligibility(row, releaseDate, categoryMaps, minReleaseDate, effectiveRules)) {
                continue;
            }

            cohort.add(new QualifiedCandidate(row, releaseDate, resolvedMeta));
            if (cohort.size() >= limit) {
                break;
            }
        }

        if (cohort.isEmpty()) {
            throw new IllegalArgumentException("No LMArena models satisfy the configured eligibility criteria");
        }

        Map<String, List<Double>> scoresByDim = new HashMap<>();
        for (CategorySpec spec : CATEGORIES) {
            scoresByDim.put(spec.key(), new ArrayList<>());
        }
        List<Double> sixDimAverages = new ArrayList<>();
        Double[] avgArr = new Double[cohort.size()];

        for (int i = 0; i < cohort.size(); i++) {
            ArenaRow baseRow = cohort.get(i).row();
            double sum = 0.0;
            int count = 0;
            for (CategorySpec spec : CATEGORIES) {
                ArenaRow catRow = categoryMaps.get(spec.key()).get(baseRow.modelName());
                if (catRow != null) {
                    double rounded = round1(catRow.rating());
                    scoresByDim.get(spec.key()).add(rounded);
                    sum += rounded;
                    count++;
                }
            }
            if (count > 0) {
                double avg = round1(sum / count);
                avgArr[i] = avg;
                sixDimAverages.add(avg);
            }
        }

        List<RadarDimensionMeta> dimMetas = new ArrayList<>(CATEGORIES.size());
        for (CategorySpec spec : CATEGORIES) {
            List<Double> vals = scoresByDim.get(spec.key());
            double avg = vals.isEmpty()
                ? 0.0
                : round1(vals.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            dimMetas.add(new RadarDimensionMeta(
                spec.key(),
                spec.label(),
                spec.description(),
                avg,
                vals.size()
            ));
        }

        List<RadarModelEntry> models = new ArrayList<>(cohort.size());
        for (int i = 0; i < cohort.size(); i++) {
            QualifiedCandidate candidate = cohort.get(i);
            ArenaRow row = candidate.row();
            List<RadarDimensionScore> dims = new ArrayList<>(CATEGORIES.size());
            int tested = 0;
            for (CategorySpec spec : CATEGORIES) {
                ArenaRow catRow = categoryMaps.get(spec.key()).get(row.modelName());
                List<Double> allDimScores = scoresByDim.get(spec.key());
                if (catRow == null) {
                    dims.add(new RadarDimensionScore(spec.key(), null, null, allDimScores.size(), List.of()));
                } else {
                    tested++;
                    double score = round1(catRow.rating());
                    List<RadarBenchmarkScore> details = new ArrayList<>();
                    details.add(new RadarBenchmarkScore(spec.description(), score));
                    if (catRow.ratingLower() != null && catRow.ratingUpper() != null) {
                        double halfCi = round1((catRow.ratingUpper() - catRow.ratingLower()) / 2.0);
                        details.add(new RadarBenchmarkScore("95% CI (±)", halfCi));
                    }
                    if (catRow.voteCount() > 0) {
                        details.add(new RadarBenchmarkScore("盲测票数", catRow.voteCount()));
                    }
                    dims.add(new RadarDimensionScore(
                        spec.key(),
                        score,
                        competitionRank(allDimScores, score),
                        allDimScores.size(),
                        List.copyOf(details)
                    ));
                }
            }

            Double sixAvg = avgArr[i];
            Double inputPrice = candidate.meta() == null ? null : candidate.meta().inputPricePerMTok();
            Double outputPrice = candidate.meta() == null ? null : candidate.meta().outputPricePerMTok();
            models.add(new RadarModelEntry(
                i + 1,
                row.modelName(),
                row.modelName(),
                formatOrganization(row.organization()),
                round1(row.rating()),
                round1Nullable(row.ratingLower()),
                round1Nullable(row.ratingUpper()),
                sixAvg,
                sixAvg == null ? null : competitionRank(sixDimAverages, sixAvg),
                candidate.releaseDate() == null ? null : candidate.releaseDate().toString(),
                normalizeLicense(row.license()),
                row.voteCount(),
                tested,
                List.copyOf(dims),
                inputPrice,
                outputPrice,
                null,
                null,
                null,
                null,
                null
            ));
        }

        RadarCriteria criteria = new RadarCriteria(
            effectiveRules.maxAgeDays(),
            minReleaseDate == null ? null : minReleaseDate.toString(),
            effectiveRules.minElo(),
            effectiveRules.minDimensionElo(),
            effectiveRules.minVotes(),
            effectiveRules.requireFullDimensions(),
            candidateCount,
            models.size()
        );

        RadarSnapshot snapshot = new RadarSnapshot(
            ModelRankingDtos.RADAR,
            DEFAULT_TITLE,
            DEFAULT_SOURCE_URL,
            fetchedAt,
            List.copyOf(dimMetas),
            List.copyOf(models),
            criteria
        );
        return EpochRadarParser.enrichPricing(snapshot, ignored -> Optional.empty());
    }

    private static boolean passesEligibility(
        ArenaRow row,
        LocalDate releaseDate,
        Map<String, Map<String, ArenaRow>> categoryMaps,
        LocalDate minReleaseDate,
        EligibilityRules rules
    ) {
        if (minReleaseDate != null && (releaseDate == null || releaseDate.isBefore(minReleaseDate))) {
            return false;
        }
        if (rules.minElo() > 0 && row.rating() + 1e-6 < rules.minElo()) {
            return false;
        }
        if (rules.minVotes() > 0 && row.voteCount() < rules.minVotes()) {
            return false;
        }

        int tested = 0;
        double minDimScore = Double.POSITIVE_INFINITY;
        for (CategorySpec spec : CATEGORIES) {
            ArenaRow catRow = categoryMaps.get(spec.key()).get(row.modelName());
            if (catRow != null) {
                tested++;
                if (catRow.rating() < minDimScore) {
                    minDimScore = catRow.rating();
                }
            }
        }
        if (rules.requireFullDimensions() && tested < CATEGORIES.size()) {
            return false;
        }
        if (rules.minDimensionElo() > 0 && (tested == 0 || minDimScore + 1e-6 < rules.minDimensionElo())) {
            return false;
        }
        return true;
    }

    private static LocalDate resolveReferenceDate(List<ArenaRow> rows, Instant fetchedAt) {
        for (ArenaRow row : rows) {
            LocalDate parsed = parseLocalDate(row.publishDate());
            if (parsed != null) {
                return parsed;
            }
        }
        Instant fallback = fetchedAt == null ? Instant.now() : fetchedAt;
        return LocalDate.ofInstant(fallback, ZoneOffset.UTC);
    }

    private static List<ArenaRow> parseRows(ObjectMapper objectMapper, byte[] content) {
        try {
            JsonNode root = objectMapper.readTree(content);
            JsonNode rowsNode = root == null ? null : root.get("rows");
            if (rowsNode == null || !rowsNode.isArray()) {
                return List.of();
            }
            List<ArenaRow> result = new ArrayList<>();
            for (JsonNode wrapper : rowsNode) {
                JsonNode row = wrapper.has("row") ? wrapper.get("row") : wrapper;
                if (row == null || !row.isObject()) {
                    continue;
                }
                String modelName = text(row.get("model_name"));
                if (modelName.isBlank() || !row.path("rating").isNumber()) {
                    continue;
                }
                result.add(new ArenaRow(
                    modelName,
                    text(row.get("organization")),
                    text(row.get("license")),
                    row.get("rating").asDouble(0.0),
                    row.path("rating_lower").isNumber() ? row.get("rating_lower").asDouble(0.0) : null,
                    row.path("rating_upper").isNumber() ? row.get("rating_upper").asDouble(0.0) : null,
                    row.path("vote_count").isNumber() ? (int) Math.round(row.get("vote_count").asDouble(0.0)) : 0,
                    text(row.get("leaderboard_publish_date"))
                ));
            }
            return result;
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Could not parse LMArena JSON response", error);
        }
    }

    static String baseModelKey(String modelName) {
        if (modelName == null) {
            return "";
        }
        return VARIANT_SUFFIX.matcher(modelName).replaceAll("").trim().toLowerCase(Locale.ROOT);
    }

    private static String formatOrganization(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Unknown";
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case "openai" -> "OpenAI";
            case "anthropic" -> "Anthropic";
            case "google" -> "Google";
            case "meta" -> "Meta";
            case "alibaba" -> "Alibaba";
            case "zai", "z.ai", "zhipu" -> "Z.ai";
            case "moonshot" -> "Moonshot";
            case "deepseek" -> "DeepSeek";
            case "xai" -> "xAI";
            case "xiaomi" -> "Xiaomi";
            case "mistral" -> "Mistral AI";
            case "minimax" -> "MiniMax";
            case "amazon" -> "Amazon";
            case "tencent" -> "Tencent";
            case "nvidia" -> "NVIDIA";
            default -> raw.trim();
        };
    }

    private static String normalizeLicense(String license) {
        if (license == null || license.isBlank()) {
            return "Closed weights";
        }
        String lower = license.toLowerCase(Locale.ROOT);
        if (lower.contains("proprietary")) {
            return "Closed weights";
        }
        if (lower.contains("mit")
            || lower.contains("apache")
            || lower.contains("bsd")
            || lower.contains("open")
            || lower.contains("gpl")
            || lower.contains("llama")
            || lower.contains("kimi")
            || lower.contains("qwen")) {
            return "Open weights";
        }
        return "Other";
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

    private static Double parsePricePerMTok(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            double perToken = node.isNumber() ? node.asDouble(-1.0) : Double.parseDouble(node.asString("").trim());
            if (!Double.isFinite(perToken) || perToken < 0.0) {
                return null;
            }
            return Math.round(perToken * 1_000_000.0 * 100.0) / 100.0;
        } catch (NumberFormatException ignored) {
            return null;
        }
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

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? "" : node.asString("").trim();
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static Double round1Nullable(Double value) {
        return value == null ? null : round1(value);
    }

    private record ArenaRow(
        String modelName,
        String organization,
        String license,
        double rating,
        Double ratingLower,
        Double ratingUpper,
        int voteCount,
        String publishDate
    ) {
    }

    private record QualifiedCandidate(
        ArenaRow row,
        LocalDate releaseDate,
        ModelMetadata meta
    ) {
    }
}
