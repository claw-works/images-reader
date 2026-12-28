package io.github.cloudbeer.imagesreader.spring;

import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig.OnFailure;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Unset properties keep the defaults of {@link ImagesReaderConfig}. */
@ConfigurationProperties("images-reader")
public class ImagesReaderProperties {

    /** Name or ARN of the deployed images-reader function. Required. */
    private String functionName;

    /** AWS region of the function. Default: the AWS SDK's region lookup. */
    private String region;

    /** Lambda endpoint, for a VPC endpoint or local testing. */
    private URI endpointOverride;

    /** "example.com" allows that host, "*.example.com" its subdomains. Empty allows every public domain. */
    private List<String> allowedDomains;

    /** What to do when an image cannot be delivered. Default: fail. */
    private OnFailure onFailure;

    /** Upper bound for one request, all its images included. Default: 30. */
    private Long timeoutSeconds;

    /** Default: 4096. */
    private Integer maxUrlLength;

    /** Default: 20. */
    private Integer maxImagesPerRequest;

    /** Parallel function invocations of this application instance. Default: 32. */
    private Integer maxConcurrency;

    /** Size limit of the request body with images inlined. Default: 30000000. */
    private Long maxPayloadBytes;

    /** Memory for the image cache, 0 to disable. Default: 64000000. */
    private Long cacheMaxBytes;

    /** Default: 600. */
    private Long cacheTtlSeconds;

    /** How long a failing URL is not tried again. Default: 30. */
    private Long failureCacheTtlSeconds;

    ImagesReaderConfig toConfig() {
        ImagesReaderConfig.Builder b = ImagesReaderConfig.builder();
        set(functionName, b::functionName);
        set(region, b::region);
        set(endpointOverride, b::endpointOverride);
        set(allowedDomains, domains -> b.allowedDomains(domains));
        set(onFailure, b::onFailure);
        set(timeoutSeconds, s -> b.timeout(Duration.ofSeconds(s)));
        set(maxUrlLength, b::maxUrlLength);
        set(maxImagesPerRequest, b::maxImagesPerRequest);
        set(maxConcurrency, b::maxConcurrency);
        set(maxPayloadBytes, b::maxPayloadBytes);
        set(cacheMaxBytes, b::cacheMaxBytes);
        set(cacheTtlSeconds, s -> b.cacheTtl(Duration.ofSeconds(s)));
        set(failureCacheTtlSeconds, s -> b.failureCacheTtl(Duration.ofSeconds(s)));
        return b.build();
    }

    private static <T> void set(T value, Consumer<T> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }

    public String getFunctionName() {
        return functionName;
    }

    public void setFunctionName(String functionName) {
        this.functionName = functionName;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public URI getEndpointOverride() {
        return endpointOverride;
    }

    public void setEndpointOverride(URI endpointOverride) {
        this.endpointOverride = endpointOverride;
    }

    public List<String> getAllowedDomains() {
        return allowedDomains;
    }

    public void setAllowedDomains(List<String> allowedDomains) {
        this.allowedDomains = allowedDomains;
    }

    public OnFailure getOnFailure() {
        return onFailure;
    }

    public void setOnFailure(OnFailure onFailure) {
        this.onFailure = onFailure;
    }

    public Long getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Long timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public Integer getMaxUrlLength() {
        return maxUrlLength;
    }

    public void setMaxUrlLength(Integer maxUrlLength) {
        this.maxUrlLength = maxUrlLength;
    }

    public Integer getMaxImagesPerRequest() {
        return maxImagesPerRequest;
    }

    public void setMaxImagesPerRequest(Integer maxImagesPerRequest) {
        this.maxImagesPerRequest = maxImagesPerRequest;
    }

    public Integer getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(Integer maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public Long getMaxPayloadBytes() {
        return maxPayloadBytes;
    }

    public void setMaxPayloadBytes(Long maxPayloadBytes) {
        this.maxPayloadBytes = maxPayloadBytes;
    }

    public Long getCacheMaxBytes() {
        return cacheMaxBytes;
    }

    public void setCacheMaxBytes(Long cacheMaxBytes) {
        this.cacheMaxBytes = cacheMaxBytes;
    }

    public Long getCacheTtlSeconds() {
        return cacheTtlSeconds;
    }

    public void setCacheTtlSeconds(Long cacheTtlSeconds) {
        this.cacheTtlSeconds = cacheTtlSeconds;
    }

    public Long getFailureCacheTtlSeconds() {
        return failureCacheTtlSeconds;
    }

    public void setFailureCacheTtlSeconds(Long failureCacheTtlSeconds) {
        this.failureCacheTtlSeconds = failureCacheTtlSeconds;
    }
}
