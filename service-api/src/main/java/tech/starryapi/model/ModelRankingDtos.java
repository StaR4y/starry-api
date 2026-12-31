package tech.starryapi.model;

import java.time.Instant;
import java.util.List;

public final class ModelRankingDtos {

    private ModelRankingDtos() {
    }

    public static final String PROGRAM_BENCH = "programbench";
    public static final String FRONTIER_BENCH = "frontierbench";
    public static final String RADAR = "radar";

    public record RankingEntry(
        int rank,
        String model,
        String organization,
        String agent,
        double score,
        Double secondaryScore
    ) {
    }

    public record RankingSnapshot(
        String benchmark,
        String title,
        String sourceUrl,
        Instant fetchedAt,
        List<RankingEntry> entries
    ) {
    }

    public record RadarDimensionMeta(
        String key,
        String label,
        String description,
        double cohortAverage,
        int scoredCount
    ) {
    }

    public record RadarBenchmarkScore(
        String name,
        double score
    ) {
    }

    public record RadarDimensionScore(
        String key,
        Double score,
        Integer rank,
        int scoredCount,
        List<RadarBenchmarkScore> benchmarks
    ) {
    }

    public record RadarModelEntry(
        int rank,
        String id,
        String model,
        String organization,
        double eci,
        Double eciCiLow,
        Double eciCiHigh,
        Double sixDimAverage,
        Integer sixDimRank,
        String releaseDate,
        String accessibility,
        int benchmarkCount,
        int testedDimensions,
        List<RadarDimensionScore> dimensions,
        Double inputPricePerMTok,
        Double outputPricePerMTok,
        Double blendedPricePerMTok,
        Double priceIndex,
        Integer priceRank,
        Double valueIndex,
        Integer valueRank
    ) {
    }

    public record RadarCriteria(
        int maxAgeDays,
        String minReleaseDate,
        int minElo,
        int minDimensionElo,
        int minVotes,
        boolean requireFullDimensions,
        int candidateCount,
        int qualifiedCount
    ) {
    }

    public record RadarSnapshot(
        String benchmark,
        String title,
        String sourceUrl,
        Instant fetchedAt,
        List<RadarDimensionMeta> dimensions,
        List<RadarModelEntry> models,
        RadarCriteria criteria
    ) {
    }

    public record BenchmarkStatus(
        String benchmark,
        String title,
        String sourceUrl,
        Instant fetchedAt,
        int entryCount,
        boolean due
    ) {
    }

    public record RankingPublicConfig(
        boolean enabled
    ) {
    }

    public record RankingSettingsResponse(
        boolean enabled,
        boolean remoteRefreshEnabled,
        String refreshCron,
        Integer maxEntries,
        String programbenchUrl,
        String frontierbenchUrl,
        String radarUrl,
        Integer radarMaxAgeDays,
        Integer radarMinElo,
        Integer radarMinDimensionElo,
        Integer radarMinVotes,
        Boolean radarRequireFullDimensions,
        String lastError,
        List<BenchmarkStatus> benchmarks
    ) {
    }

    public record UpdateRankingSettingsRequest(
        Boolean enabled,
        Boolean remoteRefreshEnabled,
        Integer maxEntries,
        String programbenchUrl,
        String frontierbenchUrl,
        String radarUrl,
        Integer radarMaxAgeDays,
        Integer radarMinElo,
        Integer radarMinDimensionElo,
        Integer radarMinVotes,
        Boolean radarRequireFullDimensions,
        Boolean refreshNow
    ) {
    }
}
