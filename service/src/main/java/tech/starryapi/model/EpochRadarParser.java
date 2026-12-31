package tech.starryapi.model;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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
 * 解析 Epoch AI {@code benchmark_data.zip} 或预构建的 {@code radar.json}，生成模型六维能力雷达快照。
 *
 * <p>各维度得分基于 Epoch AI 官方 {@code edi_scores.csv} 基准难度与斜率参数，以经验贝叶斯 1D IRT 校准
 * （先验为模型 ECI、\(\sigma = 22\)），避免模型因参与更难基准而被原始均分误伤，同时完整保留每项原始基准得分。
 */
final class EpochRadarParser {

    static final String DEFAULT_TITLE = "Epoch AI 模型六维能力图谱";
    static final String DEFAULT_SOURCE_URL = "https://epoch.ai/benchmarks";

    private static final String ECI_SCORES_ENTRY = "epoch_capabilities_index/eci_scores.csv";
    private static final String EDI_SCORES_ENTRY = "epoch_capabilities_index/edi_scores.csv";
    private static final String PROCESSED_DATA_ENTRY = "epoch_capabilities_index/processed_data_for_eci.csv";
    private static final int MAX_ZIP_ENTRIES = 512;
    private static final int MAX_CSV_ENTRY_BYTES = 4 * 1024 * 1024;
    private static final double PRIOR_SIGMA_SQ = 22.0 * 22.0;
    private static final double SCORE_ORIGIN = 115.0;
    private static final double SCORE_SPAN = 75.0;

    private record DimensionSpec(String key, String label, String description, List<String> benchmarks) {
    }

    private static final List<DimensionSpec> DIMENSIONS = List.of(
        new DimensionSpec(
            "math",
            "数学推演",
            "FrontierMath / AIME / ProofBench / MATH",
            List.of(
                "FrontierMath-Tiers-1-3-v2-Private",
                "FrontierMath-Tier-4-v2-Private",
                "FrontierMath-2025-02-28-Private",
                "FrontierMath-Tier-4-2025-07-01-Private",
                "OTIS Mock AIME 2024-2025",
                "ProofBench",
                "MATH level 5",
                "GSM8K"
            )
        ),
        new DimensionSpec(
            "coding",
            "编程工程",
            "MirrorCode / FrontierSWE / SWE-bench / PostTrainBench",
            List.of(
                "MirrorCode",
                "FrontierSWE",
                "FrontierCode",
                "SWE-bench Verified",
                "SWE-Bench Verified",
                "Aider polyglot",
                "SciCode",
                "GSO-Bench",
                "CursorBench",
                "DeepSWE",
                "Terminal Bench",
                "ALE-Bench",
                "PostTrainBench",
                "ExploitBench",
                "WebDev Arena",
                "Cybench",
                "CadEval"
            )
        ),
        new DimensionSpec(
            "reasoning",
            "前沿推理",
            "ARC-AGI-2 / SimpleBench / Chess / MazeBench",
            List.of(
                "ARC-AGI-2",
                "ARC-AGI",
                "SimpleBench",
                "Chess Puzzles",
                "Mystery Game Puzzles",
                "Furniture Assembly",
                "MazeBench",
                "VPCT",
                "BBH",
                "ARC AI2",
                "ANLI",
                "HellaSwag",
                "Winogrande",
                "PIQA"
            )
        ),
        new DimensionSpec(
            "science",
            "科学专研",
            "GPQA Diamond / CritPt v2 / EBR-bench / HLE",
            List.of(
                "GPQA diamond",
                "CritPt v2",
                "CritPt",
                "WeirdML v3",
                "WeirdML",
                "EBR-bench",
                "HLE",
                "GeoBench",
                "Surface Evolver Bench"
            )
        ),
        new DimensionSpec(
            "agentic",
            "智能体实战",
            "APEX-Agents / SpireClimb / OSWorld / Remote Labor Index",
            List.of(
                "APEX-Agents",
                "SpireClimb",
                "Remote Labor Index",
                "OSWorld 2.0",
                "OSWorld",
                "Balrog",
                "Vending-Bench 2",
                "DeepResearch Bench",
                "The Agent Company",
                "TheAgentCompany",
                "CL-bench",
                "CL-bench Life",
                "METR Time Horizons",
                "GDPval"
            )
        ),
        new DimensionSpec(
            "knowledge",
            "通识与可靠",
            "SimpleQA Verified / AA-Omniscience / DTBench / LMCA",
            List.of(
                "SimpleQA Verified",
                "AA-Omniscience",
                "DTBench",
                "LMCA",
                "ForecastBench",
                "LiveBench",
                "Fiction.LiveBench",
                "MMLU",
                "TriviaQA",
                "LAMBADA",
                "OpenBookQA"
            )
        )
    );

    private static final Map<String, String> BENCHMARK_TO_DIMENSION = buildBenchmarkMap();

    private static final List<String> FEATURED_ORG_KEYS = List.of(
        "openai",
        "anthropic",
        "google",
        "deepseek",
        "z.ai",
        "zhipu",
        "alibaba",
        "moonshot",
        "xai",
        "meta",
        "minimax",
        "mistral",
        "tencent",
        "xiaomi",
        "bytedance",
        "amazon",
        "nvidia"
    );

    private EpochRadarParser() {
    }

    static RadarSnapshot parse(
        ObjectMapper objectMapper,
        byte[] content,
        int maxBytes,
        int maxModels,
        Instant fetchedAt
    ) {
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("Model radar payload is empty");
        }
        if (content.length > maxBytes) {
            throw new IllegalArgumentException("Model radar payload exceeds configured size limit");
        }
        if (isZip(content)) {
            return parseEpochZip(content, maxModels, fetchedAt);
        }
        return parseJson(objectMapper, content, maxModels, fetchedAt);
    }

    private static boolean isZip(byte[] content) {
        return content.length >= 4
            && content[0] == 0x50
            && content[1] == 0x4B
            && (content[2] == 0x03 || content[2] == 0x05 || content[2] == 0x07);
    }

    private static RadarSnapshot parseEpochZip(byte[] content, int maxModels, Instant fetchedAt) {
        String eciCsv = null;
        String ediCsv = null;
        String processedCsv = null;
        int entriesScanned = 0;

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entriesScanned++;
                if (entriesScanned > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException("Epoch ZIP exceeds maximum entry count");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String name = normalizeZipName(entry.getName());
                if (ECI_SCORES_ENTRY.equals(name)) {
                    eciCsv = readBoundedUtf8(zis);
                } else if (EDI_SCORES_ENTRY.equals(name)) {
                    ediCsv = readBoundedUtf8(zis);
                } else if (PROCESSED_DATA_ENTRY.equals(name)) {
                    processedCsv = readBoundedUtf8(zis);
                }
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("Could not read Epoch AI ZIP payload", error);
        }

        if (eciCsv == null || processedCsv == null) {
            throw new IllegalArgumentException("Epoch AI ZIP is missing required ECI CSV files");
        }

        Map<String, EdiParams> ediParams = ediCsv == null ? Map.of() : parseEdi(ediCsv);
        Map<String, Map<String, Map<String, Double>>> observations = parseProcessedData(processedCsv);
        List<RawModel> rawModels = parseEciScores(eciCsv, observations, ediParams);
        if (rawModels.isEmpty()) {
            throw new IllegalArgumentException("Epoch AI ZIP contains no usable model radar entries");
        }

        List<RawModel> cohort = selectCohort(rawModels, Math.max(6, maxModels));
        return assembleSnapshot(cohort, DEFAULT_TITLE, DEFAULT_SOURCE_URL, fetchedAt);
    }

    private static RadarSnapshot parseJson(
        ObjectMapper objectMapper,
        byte[] content,
        int maxModels,
        Instant fetchedAt
    ) {
        try {
            JsonNode root = objectMapper.readTree(content);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Model radar payload must be a JSON object");
            }
            JsonNode modelsNode = root.get("models");
            if (modelsNode == null || !modelsNode.isArray() || modelsNode.isEmpty()) {
                throw new IllegalArgumentException("Model radar payload must include a non-empty models array");
            }
            List<RadarModelEntry> models = new ArrayList<>();
            int limit = Math.max(1, maxModels);
            for (JsonNode node : modelsNode) {
                RadarModelEntry model = parseModelNode(node);
                if (model != null) {
                    models.add(model);
                }
                if (models.size() >= limit) {
                    break;
                }
            }
            if (models.isEmpty()) {
                throw new IllegalArgumentException("Model radar payload contains no usable models");
            }
            List<RadarDimensionMeta> dimensions = parseDimensionMeta(root.get("dimensions"), models);
            String title = text(root.get("title"));
            if (title.isBlank()) {
                title = DEFAULT_TITLE;
            }
            String sourceUrl = blankToNull(text(root.get("sourceUrl")));
            if (sourceUrl == null) {
                sourceUrl = DEFAULT_SOURCE_URL;
            }
            Instant storedFetchedAt = fetchedAt != null ? fetchedAt : parseInstant(root.get("fetchedAt"));
            RadarCriteria criteria = parseCriteria(root.get("criteria"));
            return new RadarSnapshot(
                ModelRankingDtos.RADAR,
                title,
                sourceUrl,
                storedFetchedAt,
                List.copyOf(dimensions),
                List.copyOf(models),
                criteria
            );
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Could not parse model radar JSON payload", error);
        }
    }

    private static List<RawModel> parseEciScores(
        String csv,
        Map<String, Map<String, Map<String, Double>>> observations,
        Map<String, EdiParams> ediParams
    ) {
        List<Map<String, String>> rows = readCsvRows(csv);
        List<RawModel> models = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();

        for (Map<String, String> row : rows) {
            String modelKey = firstNonBlank(row.get("Model"), row.get("model"));
            String displayName = firstNonBlank(row.get("Display name"), modelKey);
            Double eci = parseDouble(row.get("eci"));
            if (modelKey.isBlank() || displayName.isBlank() || eci == null || eci <= 0) {
                continue;
            }
            if (!seenIds.add(modelKey)) {
                continue;
            }
            Map<String, Map<String, Double>> dims = observations.getOrDefault(modelKey, Map.of());
            Map<String, ComputedDimension> computedDims = new LinkedHashMap<>();
            int totalBenchmarks = 0;

            for (DimensionSpec spec : DIMENSIONS) {
                Map<String, Double> benchScores = dims.get(spec.key());
                if (benchScores == null || benchScores.isEmpty()) {
                    computedDims.put(spec.key(), new ComputedDimension(null, List.of()));
                    continue;
                }
                totalBenchmarks += benchScores.size();
                double calibrated = calibrateDimensionScore(benchScores, eci, ediParams);
                List<RadarBenchmarkScore> sortedBenchmarks = benchScores.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                    .map(entry -> new RadarBenchmarkScore(entry.getKey(), round1(entry.getValue() * 100.0)))
                    .toList();
                computedDims.put(spec.key(), new ComputedDimension(round1(calibrated), sortedBenchmarks));
            }

            int testedDims = (int) computedDims.values().stream()
                .filter(item -> item.score() != null)
                .count();
            if (testedDims < 2) {
                continue;
            }

            String org = cleanOrganization(row.get("Organization"));
            String accessibility = normalizeAccessibility(
                row.get("Accessibility group"),
                row.get("Model accessibility")
            );
            models.add(new RawModel(
                modelKey,
                displayName,
                org,
                round2(eci),
                round2Nullable(parseDouble(row.get("eci_ci_low"))),
                round2Nullable(parseDouble(row.get("eci_ci_high"))),
                firstNonBlank(row.get("date"), ""),
                accessibility,
                totalBenchmarks,
                testedDims,
                computedDims
            ));
        }

        models.sort(Comparator.comparingDouble(RawModel::eci).reversed()
            .thenComparing(Comparator.comparingInt(RawModel::testedDimensions).reversed())
            .thenComparing(RawModel::displayName));
        return models;
    }

    private static List<RawModel> selectCohort(List<RawModel> sorted, int limit) {
        if (sorted.size() <= limit) {
            return sorted;
        }
        LinkedHashMap<String, RawModel> selected = new LinkedHashMap<>();
        int primarySlots = Math.min(sorted.size(), Math.max(12, limit - 10));
        for (int i = 0; i < primarySlots; i++) {
            RawModel candidate = sorted.get(i);
            selected.put(candidate.id(), candidate);
        }

        // 确保主流厂商至少有一款代表旗舰进入六维对比池
        for (String orgKey : FEATURED_ORG_KEYS) {
            if (selected.size() >= limit) {
                break;
            }
            boolean alreadyCovered = selected.values().stream()
                .anyMatch(item -> orgMatches(item.organization(), orgKey));
            if (alreadyCovered) {
                continue;
            }
            sorted.stream()
                .filter(item -> orgMatches(item.organization(), orgKey) && item.testedDimensions() >= 3)
                .findFirst()
                .ifPresent(item -> selected.put(item.id(), item));
        }

        for (RawModel candidate : sorted) {
            if (selected.size() >= limit) {
                break;
            }
            selected.putIfAbsent(candidate.id(), candidate);
        }

        List<RawModel> result = new ArrayList<>(selected.values());
        result.sort(Comparator.comparingDouble(RawModel::eci).reversed()
            .thenComparing(RawModel::displayName));
        return result;
    }

    private static RadarSnapshot assembleSnapshot(
        List<RawModel> cohort,
        String title,
        String sourceUrl,
        Instant fetchedAt
    ) {
        Map<String, List<Double>> scoresByDim = new HashMap<>();
        for (DimensionSpec spec : DIMENSIONS) {
            scoresByDim.put(spec.key(), new ArrayList<>());
        }
        List<Double> sixDimAverages = new ArrayList<>();

        Map<String, Double> modelSixDimAvg = new HashMap<>();
        for (RawModel model : cohort) {
            double sum = 0.0;
            int count = 0;
            for (DimensionSpec spec : DIMENSIONS) {
                Double score = model.dimensions().get(spec.key()).score();
                if (score != null) {
                    scoresByDim.get(spec.key()).add(score);
                    sum += score;
                    count++;
                }
            }
            if (count > 0) {
                double avg = round1(sum / count);
                modelSixDimAvg.put(model.id(), avg);
                sixDimAverages.add(avg);
            }
        }

        List<RadarDimensionMeta> dimMetas = new ArrayList<>();
        for (DimensionSpec spec : DIMENSIONS) {
            List<Double> dimScores = scoresByDim.get(spec.key());
            double avg = dimScores.isEmpty()
                ? 0.0
                : round1(dimScores.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            dimMetas.add(new RadarDimensionMeta(
                spec.key(),
                spec.label(),
                spec.description(),
                avg,
                dimScores.size()
            ));
        }

        List<RadarModelEntry> entries = new ArrayList<>(cohort.size());
        for (int i = 0; i < cohort.size(); i++) {
            RawModel model = cohort.get(i);
            Double avg = modelSixDimAvg.get(model.id());
            Integer avgRank = avg == null ? null : competitionRank(sixDimAverages, avg);
            List<RadarDimensionScore> dimScores = new ArrayList<>(DIMENSIONS.size());
            for (DimensionSpec spec : DIMENSIONS) {
                ComputedDimension computed = model.dimensions().get(spec.key());
                List<Double> allDimScores = scoresByDim.get(spec.key());
                Integer dimRank = computed.score() == null ? null : competitionRank(allDimScores, computed.score());
                dimScores.add(new RadarDimensionScore(
                    spec.key(),
                    computed.score(),
                    dimRank,
                    allDimScores.size(),
                    computed.benchmarks()
                ));
            }
            entries.add(new RadarModelEntry(
                i + 1,
                model.id(),
                model.displayName(),
                model.organization(),
                model.eci(),
                model.eciCiLow(),
                model.eciCiHigh(),
                avg,
                avgRank,
                blankToNull(model.releaseDate()),
                model.accessibility(),
                model.benchmarkCount(),
                model.testedDimensions(),
                List.copyOf(dimScores),
                null,
                null,
                null,
                null,
                null,
                null,
                null
            ));
        }

        return new RadarSnapshot(
            ModelRankingDtos.RADAR,
            title,
            sourceUrl,
            fetchedAt,
            List.copyOf(dimMetas),
            List.copyOf(entries),
            null
        );
    }

    private static double calibrateDimensionScore(
        Map<String, Double> observations,
        double priorEci,
        Map<String, EdiParams> ediParams
    ) {
        boolean hasEdi = observations.keySet().stream()
            .anyMatch(name -> ediParams.containsKey(name.toLowerCase(Locale.ROOT)));
        if (!hasEdi) {
            return clamp(
                observations.values().stream().mapToDouble(Double::doubleValue).average().orElse(0.0) * 100.0,
                5.0,
                100.0
            );
        }

        double lo = 60.0;
        double hi = 240.0;
        for (int iter = 0; iter < 55; iter++) {
            double mid = 0.5 * (lo + hi);
            double grad = -(mid - priorEci) / PRIOR_SIGMA_SQ;
            for (Map.Entry<String, Double> entry : observations.entrySet()) {
                EdiParams params = ediParams.get(entry.getKey().toLowerCase(Locale.ROOT));
                if (params == null) {
                    continue;
                }
                double prob = sigmoid(params.slope() * (mid - params.edi()));
                grad += params.slope() * (entry.getValue() - prob);
            }
            if (grad > 0.0) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        double theta = 0.5 * (lo + hi);
        return clamp((theta - SCORE_ORIGIN) / SCORE_SPAN * 100.0, 5.0, 100.0);
    }

    private static double sigmoid(double x) {
        if (x >= 0.0) {
            double z = Math.exp(-x);
            return 1.0 / (1.0 + z);
        }
        double z = Math.exp(x);
        return z / (1.0 + z);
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

    private static Map<String, EdiParams> parseEdi(String csv) {
        Map<String, EdiParams> map = new HashMap<>();
        for (Map<String, String> row : readCsvRows(csv)) {
            String name = row.getOrDefault("benchmark_name", "").trim();
            Double edi = parseDouble(row.get("edi"));
            Double slope = parseDouble(row.get("estimated_slope_scaled"));
            if (!name.isBlank() && edi != null && slope != null && slope > 0.0) {
                map.put(name.toLowerCase(Locale.ROOT), new EdiParams(edi, slope));
            }
        }
        return map;
    }

    private static Map<String, Map<String, Map<String, Double>>> parseProcessedData(String csv) {
        Map<String, Map<String, Map<String, Double>>> result = new HashMap<>();
        for (Map<String, String> row : readCsvRows(csv)) {
            String model = firstNonBlank(row.get("Model"), row.get("model"));
            String benchmark = row.getOrDefault("benchmark", "").trim();
            Double score = parseDouble(firstNonBlank(row.get("performance"), row.get("score")));
            if (model.isBlank() || benchmark.isBlank() || score == null) {
                continue;
            }
            String dim = BENCHMARK_TO_DIMENSION.get(benchmark.toLowerCase(Locale.ROOT));
            if (dim == null) {
                continue;
            }
            double bounded = clamp(score, 0.0, 1.0);
            result.computeIfAbsent(model, ignored -> new HashMap<>())
                .computeIfAbsent(dim, ignored -> new HashMap<>())
                .merge(benchmark, bounded, Math::max);
        }
        return result;
    }

    private static List<RadarDimensionMeta> parseDimensionMeta(JsonNode node, List<RadarModelEntry> models) {
        if (node != null && node.isArray() && !node.isEmpty()) {
            List<RadarDimensionMeta> metas = new ArrayList<>();
            for (JsonNode item : node) {
                String key = text(item.get("key"));
                String label = text(item.get("label"));
                if (!key.isBlank() && !label.isBlank()) {
                    metas.add(new RadarDimensionMeta(
                        key,
                        label,
                        text(item.get("description")),
                        item.path("cohortAverage").asDouble(0.0),
                        item.path("scoredCount").asInt(0)
                    ));
                }
            }
            if (!metas.isEmpty()) {
                return metas;
            }
        }
        List<RadarDimensionMeta> fallback = new ArrayList<>();
        for (DimensionSpec spec : DIMENSIONS) {
            List<Double> values = models.stream()
                .flatMap(m -> m.dimensions().stream())
                .filter(d -> spec.key().equals(d.key()) && d.score() != null)
                .map(RadarDimensionScore::score)
                .toList();
            double avg = values.isEmpty()
                ? 0.0
                : round1(values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            fallback.add(new RadarDimensionMeta(spec.key(), spec.label(), spec.description(), avg, values.size()));
        }
        return fallback;
    }

    private static RadarCriteria parseCriteria(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new RadarCriteria(
            node.path("maxAgeDays").asInt(0),
            blankToNull(text(node.get("minReleaseDate"))),
            node.path("minElo").asInt(0),
            node.path("minDimensionElo").asInt(0),
            node.path("minVotes").asInt(0),
            node.path("requireFullDimensions").asBoolean(true),
            node.path("candidateCount").asInt(0),
            node.path("qualifiedCount").asInt(0)
        );
    }

    private static RadarModelEntry parseModelNode(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String model = text(node.get("model"));
        if (model.isBlank() || !node.path("eci").isNumber()) {
            return null;
        }
        String id = firstNonBlank(text(node.get("id")), model);
        List<RadarDimensionScore> dims = new ArrayList<>();
        JsonNode dimsNode = node.get("dimensions");
        if (dimsNode != null && dimsNode.isArray()) {
            for (JsonNode dimNode : dimsNode) {
                String key = text(dimNode.get("key"));
                if (key.isBlank()) {
                    continue;
                }
                Double score = dimNode.path("score").isNumber() ? dimNode.get("score").asDouble(0.0) : null;
                Integer rank = dimNode.path("rank").isNumber() ? dimNode.get("rank").asInt(0) : null;
                int scoredCount = dimNode.path("scoredCount").asInt(0);
                List<RadarBenchmarkScore> benchmarks = new ArrayList<>();
                JsonNode benchNode = dimNode.get("benchmarks");
                if (benchNode != null && benchNode.isArray()) {
                    for (JsonNode b : benchNode) {
                        String bName = text(b.get("name"));
                        if (!bName.isBlank() && b.path("score").isNumber()) {
                            benchmarks.add(new RadarBenchmarkScore(bName, b.get("score").asDouble(0.0)));
                        }
                    }
                }
                dims.add(new RadarDimensionScore(key, score, rank, scoredCount, List.copyOf(benchmarks)));
            }
        }
        Double eciCiLow = node.path("eciCiLow").isNumber() ? node.get("eciCiLow").asDouble(0.0) : null;
        Double eciCiHigh = node.path("eciCiHigh").isNumber() ? node.get("eciCiHigh").asDouble(0.0) : null;
        Double sixDimAverage = node.path("sixDimAverage").isNumber() ? node.get("sixDimAverage").asDouble(0.0) : null;
        Integer sixDimRank = node.path("sixDimRank").isNumber() ? node.get("sixDimRank").asInt(0) : null;
        Double inputPrice = node.path("inputPricePerMTok").isNumber() ? node.get("inputPricePerMTok").asDouble(0.0) : null;
        Double outputPrice = node.path("outputPricePerMTok").isNumber() ? node.get("outputPricePerMTok").asDouble(0.0) : null;
        Double blendedPrice = node.path("blendedPricePerMTok").isNumber() ? node.get("blendedPricePerMTok").asDouble(0.0) : null;
        Double priceIndex = node.path("priceIndex").isNumber() ? node.get("priceIndex").asDouble(0.0) : null;
        Integer priceRank = node.path("priceRank").isNumber() ? node.get("priceRank").asInt(0) : null;
        Double valueIndex = node.path("valueIndex").isNumber() ? node.get("valueIndex").asDouble(0.0) : null;
        Integer valueRank = node.path("valueRank").isNumber() ? node.get("valueRank").asInt(0) : null;
        return new RadarModelEntry(
            node.path("rank").asInt(0),
            id,
            model,
            text(node.get("organization")),
            node.get("eci").asDouble(0.0),
            eciCiLow,
            eciCiHigh,
            sixDimAverage,
            sixDimRank,
            blankToNull(text(node.get("releaseDate"))),
            firstNonBlank(text(node.get("accessibility")), "Other"),
            node.path("benchmarkCount").asInt(0),
            node.path("testedDimensions").asInt(0),
            List.copyOf(dims),
            inputPrice,
            outputPrice,
            blendedPrice,
            priceIndex,
            priceRank,
            valueIndex,
            valueRank
        );
    }

    record PricePerMTok(double input, double output) {
    }

    static RadarSnapshot enrichPricing(
        RadarSnapshot snapshot,
        Function<String, Optional<PricePerMTok>> priceLookup
    ) {
        if (snapshot == null || snapshot.models() == null || snapshot.models().isEmpty() || priceLookup == null) {
            return snapshot;
        }
        List<PricePerMTok> resolved = new ArrayList<>(snapshot.models().size());
        List<Double> priceIndices = new ArrayList<>();
        List<Double> valueIndices = new ArrayList<>();
        Double[] pIdxArr = new Double[snapshot.models().size()];
        Double[] vIdxArr = new Double[snapshot.models().size()];
        Double[] blendedArr = new Double[snapshot.models().size()];

        for (int i = 0; i < snapshot.models().size(); i++) {
            RadarModelEntry entry = snapshot.models().get(i);
            Optional<PricePerMTok> price = priceLookup.apply(entry.model());
            if (price.isEmpty() && entry.inputPricePerMTok() != null && entry.outputPricePerMTok() != null) {
                price = Optional.of(new PricePerMTok(entry.inputPricePerMTok(), entry.outputPricePerMTok()));
            }
            if (price.isPresent() && (price.get().input() > 0.0 || price.get().output() > 0.0)) {
                PricePerMTok pair = price.get();
                resolved.add(pair);
                double blended = round2((3.0 * pair.input() + pair.output()) / 4.0);
                double pIdx = computePriceIndex(blended);
                blendedArr[i] = blended;
                pIdxArr[i] = pIdx;
                priceIndices.add(pIdx);
                if (entry.sixDimAverage() != null) {
                    double vIdx = computeValueIndex(entry.sixDimAverage(), pIdx);
                    vIdxArr[i] = vIdx;
                    valueIndices.add(vIdx);
                }
            } else {
                resolved.add(null);
            }
        }

        List<RadarModelEntry> enriched = new ArrayList<>(snapshot.models().size());
        for (int i = 0; i < snapshot.models().size(); i++) {
            RadarModelEntry entry = snapshot.models().get(i);
            PricePerMTok pair = resolved.get(i);
            Double pIdx = pIdxArr[i];
            Double vIdx = vIdxArr[i];
            enriched.add(new RadarModelEntry(
                entry.rank(),
                entry.id(),
                entry.model(),
                entry.organization(),
                entry.eci(),
                entry.eciCiLow(),
                entry.eciCiHigh(),
                entry.sixDimAverage(),
                entry.sixDimRank(),
                entry.releaseDate(),
                entry.accessibility(),
                entry.benchmarkCount(),
                entry.testedDimensions(),
                entry.dimensions(),
                pair == null ? null : round2(pair.input()),
                pair == null ? null : round2(pair.output()),
                blendedArr[i],
                pIdx,
                pIdx == null ? null : competitionRank(priceIndices, pIdx),
                vIdx,
                vIdx == null ? null : competitionRank(valueIndices, vIdx)
            ));
        }

        return new RadarSnapshot(
            snapshot.benchmark(),
            snapshot.title(),
            snapshot.sourceUrl(),
            snapshot.fetchedAt(),
            snapshot.dimensions(),
            List.copyOf(enriched),
            snapshot.criteria()
        );
    }

    static double computePriceIndex(double blendedPricePerMTok) {
        double safe = Math.max(0.15, blendedPricePerMTok);
        double score = 98.0 - 10.8 * (Math.log(safe / 0.20) / Math.log(2.0));
        return round1(clamp(score, 10.0, 99.0));
    }

    static double computeValueIndex(double capabilityScore, double priceIndex) {
        // 兼容 LMArena Elo（约 1420~1560）与 0~100 校准分两种量纲
        double normalizedCapability = capabilityScore > 200.0
            ? clamp((capabilityScore - 1420.0) / 1.4, 10.0, 99.0)
            : clamp(capabilityScore, 10.0, 99.0);
        return round1(clamp(0.55 * normalizedCapability + 0.45 * priceIndex, 10.0, 99.0));
    }

    private static List<Map<String, String>> readCsvRows(String csv) {
        List<List<String>> parsed = parseCsv(csv);
        if (parsed.size() < 2) {
            return List.of();
        }
        List<String> headers = parsed.get(0);
        if (!headers.isEmpty() && headers.get(0).startsWith("\uFEFF")) {
            headers = new ArrayList<>(headers);
            headers.set(0, headers.get(0).substring(1));
        }
        List<Map<String, String>> rows = new ArrayList<>(parsed.size() - 1);
        for (int i = 1; i < parsed.size(); i++) {
            List<String> values = parsed.get(i);
            if (values.isEmpty() || (values.size() == 1 && values.get(0).isBlank())) {
                continue;
            }
            Map<String, String> row = new HashMap<>(headers.size() * 2);
            for (int col = 0; col < headers.size() && col < values.size(); col++) {
                row.put(headers.get(col), values.get(col));
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = text.length();

        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                currentRow.add(field.toString());
                field.setLength(0);
            } else if (ch == '\r') {
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
                currentRow.add(field.toString());
                field.setLength(0);
                rows.add(currentRow);
                currentRow = new ArrayList<>();
            } else if (ch == '\n') {
                currentRow.add(field.toString());
                field.setLength(0);
                rows.add(currentRow);
                currentRow = new ArrayList<>();
            } else {
                field.append(ch);
            }
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    private static String readBoundedUtf8(ZipInputStream zis) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = zis.read(buffer)) != -1) {
            total += read;
            if (total > MAX_CSV_ENTRY_BYTES) {
                throw new IllegalArgumentException("Epoch ZIP CSV entry exceeds maximum decompressed size");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String normalizeZipName(String name) {
        if (name == null) {
            return "";
        }
        return name.replace('\\', '/').replaceFirst("^\\./+", "");
    }

    private static String cleanOrganization(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Unknown";
        }
        String trimmed = raw.trim();
        int comma = trimmed.indexOf(',');
        return comma > 0 ? trimmed.substring(0, comma).trim() : trimmed;
    }

    private static String normalizeAccessibility(String group, String detail) {
        String combined = (firstNonBlank(group, "") + " " + firstNonBlank(detail, "")).toLowerCase(Locale.ROOT);
        if (combined.contains("open weights")) {
            return "Open weights";
        }
        if (combined.contains("closed weights") || combined.contains("api access")) {
            return "Closed weights";
        }
        return "Other";
    }

    private static boolean orgMatches(String organization, String key) {
        String normalized = organization == null ? "" : organization.toLowerCase(Locale.ROOT);
        return normalized.contains(key);
    }

    private static Map<String, String> buildBenchmarkMap() {
        Map<String, String> map = new HashMap<>();
        for (DimensionSpec spec : DIMENSIONS) {
            for (String benchmark : spec.benchmarks()) {
                map.put(benchmark.toLowerCase(Locale.ROOT), spec.key());
            }
        }
        return Map.copyOf(map);
    }

    private static Double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Instant parseInstant(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            if (node.isString()) {
                return Instant.parse(node.asString(""));
            }
            if (node.isNumber()) {
                long value = node.asLong(0L);
                return value > 10_000_000_000L ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? "" : node.asString("").trim();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? "" : second.trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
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

    private static Double round2Nullable(Double value) {
        return value == null ? null : round2(value);
    }

    private record EdiParams(double edi, double slope) {
    }

    private record ComputedDimension(Double score, List<RadarBenchmarkScore> benchmarks) {
    }

    private record RawModel(
        String id,
        String displayName,
        String organization,
        double eci,
        Double eciCiLow,
        Double eciCiHigh,
        String releaseDate,
        String accessibility,
        int benchmarkCount,
        int testedDimensions,
        Map<String, ComputedDimension> dimensions
    ) {
    }
}
