package tech.starryapi.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "starry.model-pricing")
public class OfficialModelPricingProperties {

    public static final String DEFAULT_SOURCE_URL =
        "https://raw.githubusercontent.com/Wei-Shaw/model-price-repo/main/model_prices_and_context_window.json";
    public static final String DEFAULT_CHECKSUM_URL =
        "https://raw.githubusercontent.com/Wei-Shaw/model-price-repo/main/model_prices_and_context_window.sha256";
    public static final String DEFAULT_FALLBACK_SOURCE_URL =
        "https://fastly.jsdelivr.net/gh/Wei-Shaw/model-price-repo@main/model_prices_and_context_window.json";
    public static final String DEFAULT_FALLBACK_CHECKSUM_URL =
        "https://fastly.jsdelivr.net/gh/Wei-Shaw/model-price-repo@main/model_prices_and_context_window.sha256";

    private boolean remoteRefreshEnabled = true;
    private boolean syncCatalogIds = true;
    private String sourceUrl = DEFAULT_SOURCE_URL;
    private String checksumUrl = DEFAULT_CHECKSUM_URL;
    private String fallbackSourceUrl = DEFAULT_FALLBACK_SOURCE_URL;
    private String fallbackChecksumUrl = DEFAULT_FALLBACK_CHECKSUM_URL;
    private int maxCatalogBytes = 4 * 1024 * 1024;
    private String cacheDir = System.getProperty("user.home") + "/.starry-api/model-pricing";
    private String refreshInterval = "PT10M";

    public boolean isRemoteRefreshEnabled() {
        return remoteRefreshEnabled;
    }

    public void setRemoteRefreshEnabled(boolean remoteRefreshEnabled) {
        this.remoteRefreshEnabled = remoteRefreshEnabled;
    }

    public boolean isSyncCatalogIds() {
        return syncCatalogIds;
    }

    public void setSyncCatalogIds(boolean syncCatalogIds) {
        this.syncCatalogIds = syncCatalogIds;
    }

    public String getSourceUrl() {
        return sourceUrl;
    }

    public void setSourceUrl(String sourceUrl) {
        this.sourceUrl = sourceUrl;
    }

    public String getChecksumUrl() {
        return checksumUrl;
    }

    public void setChecksumUrl(String checksumUrl) {
        this.checksumUrl = checksumUrl;
    }

    public String getFallbackSourceUrl() {
        return fallbackSourceUrl;
    }

    public void setFallbackSourceUrl(String fallbackSourceUrl) {
        this.fallbackSourceUrl = fallbackSourceUrl;
    }

    public String getFallbackChecksumUrl() {
        return fallbackChecksumUrl;
    }

    public void setFallbackChecksumUrl(String fallbackChecksumUrl) {
        this.fallbackChecksumUrl = fallbackChecksumUrl;
    }

    public int getMaxCatalogBytes() {
        return maxCatalogBytes;
    }

    public void setMaxCatalogBytes(int maxCatalogBytes) {
        this.maxCatalogBytes = maxCatalogBytes;
    }

    public String getCacheDir() {
        return cacheDir;
    }

    public void setCacheDir(String cacheDir) {
        this.cacheDir = cacheDir;
    }

    public String getRefreshInterval() {
        return refreshInterval;
    }

    public void setRefreshInterval(String refreshInterval) {
        this.refreshInterval = refreshInterval;
    }
}
