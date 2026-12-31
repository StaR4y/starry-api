package tech.starryapi.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "starry.model-ranking")
public class ModelRankingProperties {

    private boolean enabled = true;
    private boolean remoteRefreshEnabled = true;
    private String cacheDir = System.getProperty("user.home") + "/.starry-api/model-ranking";
    private String refreshCron = "0 40 4 * * *";
    private int maxBytes = 1024 * 1024;
    private int radarMaxBytes = 8 * 1024 * 1024;
    private int maxEntries = 12;
    private int radarMaxModels = 40;
    private String programbenchUrl =
        "https://raw.githubusercontent.com/StaR4y/ai-benchmark-ranking/main/data/programbench.json";
    private String frontierbenchUrl =
        "https://raw.githubusercontent.com/StaR4y/ai-benchmark-ranking/main/data/frontierbench.json";
    private String radarUrl = "https://aihot.news/leaderboard";
    private String radarMetadataUrl = "https://openrouter.ai/api/v1/models";
    private int radarMaxAgeDays = 180;
    private int radarMinElo = 64;
    private int radarMinDimensionElo = 60;
    private int radarMinVotes = 15;
    private boolean radarRequireFullDimensions = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRemoteRefreshEnabled() {
        return remoteRefreshEnabled;
    }

    public void setRemoteRefreshEnabled(boolean remoteRefreshEnabled) {
        this.remoteRefreshEnabled = remoteRefreshEnabled;
    }

    public String getCacheDir() {
        return cacheDir;
    }

    public void setCacheDir(String cacheDir) {
        this.cacheDir = cacheDir;
    }

    public String getRefreshCron() {
        return refreshCron;
    }

    public void setRefreshCron(String refreshCron) {
        this.refreshCron = refreshCron;
    }

    public int getMaxBytes() {
        return maxBytes;
    }

    public void setMaxBytes(int maxBytes) {
        this.maxBytes = maxBytes;
    }

    public int getRadarMaxBytes() {
        return radarMaxBytes;
    }

    public void setRadarMaxBytes(int radarMaxBytes) {
        this.radarMaxBytes = radarMaxBytes;
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    public void setMaxEntries(int maxEntries) {
        this.maxEntries = maxEntries;
    }

    public int getRadarMaxModels() {
        return radarMaxModels;
    }

    public void setRadarMaxModels(int radarMaxModels) {
        this.radarMaxModels = radarMaxModels;
    }

    public String getProgrambenchUrl() {
        return programbenchUrl;
    }

    public void setProgrambenchUrl(String programbenchUrl) {
        this.programbenchUrl = programbenchUrl;
    }

    public String getFrontierbenchUrl() {
        return frontierbenchUrl;
    }

    public void setFrontierbenchUrl(String frontierbenchUrl) {
        this.frontierbenchUrl = frontierbenchUrl;
    }

    public String getRadarUrl() {
        return radarUrl;
    }

    public void setRadarUrl(String radarUrl) {
        this.radarUrl = radarUrl;
    }

    public String getRadarMetadataUrl() {
        return radarMetadataUrl;
    }

    public void setRadarMetadataUrl(String radarMetadataUrl) {
        this.radarMetadataUrl = radarMetadataUrl;
    }

    public int getRadarMaxAgeDays() {
        return radarMaxAgeDays;
    }

    public void setRadarMaxAgeDays(int radarMaxAgeDays) {
        this.radarMaxAgeDays = radarMaxAgeDays;
    }

    public int getRadarMinElo() {
        return radarMinElo;
    }

    public void setRadarMinElo(int radarMinElo) {
        this.radarMinElo = radarMinElo;
    }

    public int getRadarMinDimensionElo() {
        return radarMinDimensionElo;
    }

    public void setRadarMinDimensionElo(int radarMinDimensionElo) {
        this.radarMinDimensionElo = radarMinDimensionElo;
    }

    public int getRadarMinVotes() {
        return radarMinVotes;
    }

    public void setRadarMinVotes(int radarMinVotes) {
        this.radarMinVotes = radarMinVotes;
    }

    public boolean isRadarRequireFullDimensions() {
        return radarRequireFullDimensions;
    }

    public void setRadarRequireFullDimensions(boolean radarRequireFullDimensions) {
        this.radarRequireFullDimensions = radarRequireFullDimensions;
    }

    public String urlFor(String benchmark) {
        return switch (benchmark) {
            case ModelRankingDtos.PROGRAM_BENCH -> programbenchUrl;
            case ModelRankingDtos.FRONTIER_BENCH -> frontierbenchUrl;
            case ModelRankingDtos.RADAR -> radarUrl;
            default -> throw new IllegalArgumentException("Unknown model ranking benchmark");
        };
    }
}
