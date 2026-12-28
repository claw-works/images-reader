package io.github.cloudbeer.imagesreader;

import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Consumer;

/** Immutable settings. Only {@code functionName} is required. */
public final class ImagesReaderConfig {

    /** What to do when a single image cannot be delivered. */
    public enum OnFailure {
        /** Throw an {@link ImagesReaderException}; the model is not called. */
        FAIL,
        /**
         * Replace the image with the text {@code [image unavailable: CODE]} and carry on. Suits chats
         * that resend their history, where one expired link would otherwise break every later turn.
         */
        REPLACE_WITH_TEXT
    }

    private final Builder b;

    private ImagesReaderConfig(Builder builder) {
        this.b = builder;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reads {@code images-reader.*} keys, named as in the Spring Boot starter:
     * {@code images-reader.function-name}, {@code images-reader.allowed-domains=a.com,*.b.com},
     * {@code images-reader.timeout-seconds} and so on. Absent keys keep their default.
     */
    public static ImagesReaderConfig fromProperties(Properties properties) {
        Builder builder = builder();
        PropertyReader p = new PropertyReader(properties);
        p.read("function-name", builder::functionName);
        p.read("region", builder::region);
        p.read("endpoint-override", v -> builder.endpointOverride(URI.create(v)));
        p.read("allowed-domains", v -> builder.allowedDomains(List.of(v.split(","))));
        p.read("on-failure", v -> builder.onFailure(OnFailure.valueOf(v.toUpperCase().replace('-', '_'))));
        p.read("timeout-seconds", v -> builder.timeout(Duration.ofSeconds(Long.parseLong(v))));
        p.read("max-url-length", v -> builder.maxUrlLength(Integer.parseInt(v)));
        p.read("max-images-per-request", v -> builder.maxImagesPerRequest(Integer.parseInt(v)));
        p.read("max-concurrency", v -> builder.maxConcurrency(Integer.parseInt(v)));
        p.read("max-payload-bytes", v -> builder.maxPayloadBytes(Long.parseLong(v)));
        p.read("cache-max-bytes", v -> builder.cacheMaxBytes(Long.parseLong(v)));
        p.read("cache-ttl-seconds", v -> builder.cacheTtl(Duration.ofSeconds(Long.parseLong(v))));
        p.read("failure-cache-ttl-seconds", v -> builder.failureCacheTtl(Duration.ofSeconds(Long.parseLong(v))));
        return builder.build();
    }

    public String functionName() {
        return b.functionName;
    }

    /** Null means the AWS SDK's default region lookup. */
    public String region() {
        return b.region;
    }

    public URI endpointOverride() {
        return b.endpointOverride;
    }

    public List<String> allowedDomains() {
        return b.allowedDomains;
    }

    public OnFailure onFailure() {
        return b.onFailure;
    }

    public Duration timeout() {
        return b.timeout;
    }

    public int maxUrlLength() {
        return b.maxUrlLength;
    }

    public int maxImagesPerRequest() {
        return b.maxImagesPerRequest;
    }

    public int maxConcurrency() {
        return b.maxConcurrency;
    }

    public long maxPayloadBytes() {
        return b.maxPayloadBytes;
    }

    public long cacheMaxBytes() {
        return b.cacheMaxBytes;
    }

    public Duration cacheTtl() {
        return b.cacheTtl;
    }

    public Duration failureCacheTtl() {
        return b.failureCacheTtl;
    }

    private record PropertyReader(Properties properties) {
        void read(String key, Consumer<String> setter) {
            String value = properties.getProperty("images-reader." + key);
            if (value == null || value.isBlank()) {
                return;
            }
            try {
                setter.accept(value.trim());
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("images-reader." + key + ": invalid value '" + value + "'", e);
            }
        }
    }

    public static final class Builder {

        private String functionName;
        private String region;
        private URI endpointOverride;
        private List<String> allowedDomains = List.of();
        private OnFailure onFailure = OnFailure.FAIL;
        private Duration timeout = Duration.ofSeconds(30);
        private int maxUrlLength = 4096;
        private int maxImagesPerRequest = 20;
        private int maxConcurrency = 32;
        private long maxPayloadBytes = 30_000_000;
        private long cacheMaxBytes = 64_000_000;
        private Duration cacheTtl = Duration.ofMinutes(10);
        private Duration failureCacheTtl = Duration.ofSeconds(30);

        private Builder() {}

        private Builder(Builder o) {
            functionName = o.functionName;
            region = o.region;
            endpointOverride = o.endpointOverride;
            allowedDomains = o.allowedDomains;
            onFailure = o.onFailure;
            timeout = o.timeout;
            maxUrlLength = o.maxUrlLength;
            maxImagesPerRequest = o.maxImagesPerRequest;
            maxConcurrency = o.maxConcurrency;
            maxPayloadBytes = o.maxPayloadBytes;
            cacheMaxBytes = o.cacheMaxBytes;
            cacheTtl = o.cacheTtl;
            failureCacheTtl = o.failureCacheTtl;
        }

        /** Name or ARN of the deployed images-reader function. */
        public Builder functionName(String functionName) {
            this.functionName = functionName;
            return this;
        }

        public Builder region(String region) {
            this.region = region;
            return this;
        }

        /** For a Lambda VPC endpoint or local testing. */
        public Builder endpointOverride(URI endpointOverride) {
            this.endpointOverride = endpointOverride;
            return this;
        }

        /**
         * {@code example.com} allows that host only, {@code *.example.com} its subdomains only. Empty
         * allows every public domain. The function enforces this, together with its own allowlist.
         */
        public Builder allowedDomains(Collection<String> allowedDomains) {
            this.allowedDomains =
                    allowedDomains.stream().map(String::trim).filter(d -> !d.isEmpty()).toList();
            return this;
        }

        public Builder allowedDomains(String... allowedDomains) {
            return allowedDomains(List.of(allowedDomains));
        }

        public Builder onFailure(OnFailure onFailure) {
            this.onFailure = Objects.requireNonNull(onFailure);
            return this;
        }

        /** Upper bound for one payload, all its images included. */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder maxUrlLength(int maxUrlLength) {
            this.maxUrlLength = maxUrlLength;
            return this;
        }

        public Builder maxImagesPerRequest(int maxImagesPerRequest) {
            this.maxImagesPerRequest = maxImagesPerRequest;
            return this;
        }

        /** Parallel function invocations, shared by all requests of this instance. */
        public Builder maxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        /** Size limit of the resulting payload. Keep it below the limit of the model endpoint. */
        public Builder maxPayloadBytes(long maxPayloadBytes) {
            this.maxPayloadBytes = maxPayloadBytes;
            return this;
        }

        /** 0 disables the cache. */
        public Builder cacheMaxBytes(long cacheMaxBytes) {
            this.cacheMaxBytes = cacheMaxBytes;
            return this;
        }

        public Builder cacheTtl(Duration cacheTtl) {
            this.cacheTtl = cacheTtl;
            return this;
        }

        /** How long a failing URL is not tried again. Limits hammering of a broken origin. */
        public Builder failureCacheTtl(Duration failureCacheTtl) {
            this.failureCacheTtl = failureCacheTtl;
            return this;
        }

        public ImagesReaderConfig build() {
            check(functionName != null && !functionName.isBlank(), "functionName is required");
            check(!timeout.isNegative() && !timeout.isZero(), "timeout must be positive");
            check(maxUrlLength > 0, "maxUrlLength must be positive");
            check(maxImagesPerRequest > 0, "maxImagesPerRequest must be positive");
            check(maxConcurrency > 0, "maxConcurrency must be positive");
            check(maxPayloadBytes > 0, "maxPayloadBytes must be positive");
            check(cacheMaxBytes >= 0, "cacheMaxBytes must not be negative");
            check(!cacheTtl.isNegative(), "cacheTtl must not be negative");
            check(!failureCacheTtl.isNegative(), "failureCacheTtl must not be negative");
            return new ImagesReaderConfig(new Builder(this));
        }

        private static void check(boolean condition, String message) {
            if (!condition) {
                throw new IllegalArgumentException(message);
            }
        }
    }
}
