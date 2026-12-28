package io.github.cloudbeer.imagesreader;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig.OnFailure;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Replaces http(s) image URLs in an OpenAI request body with base64 data URIs.
 *
 * <p>Handles {@code image_url} parts in Chat Completions {@code messages} and {@code input_image} parts
 * in Responses {@code input}. Everything else in the body is left as it is. Create one instance per
 * application: it owns a thread pool and a cache. Thread-safe.
 */
public final class ImagesReader implements AutoCloseable {

    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    // The default of 20 million characters is too low for a body with inline images.
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxStringLength(Integer.MAX_VALUE)
                            .build())
                    .build())
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            // Parsers disagree on which duplicate wins, so one could hide a URL from this class.
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    private static final int QUEUE_PER_THREAD = 20;

    private final ImagesReaderConfig config;
    private final ImageFetcher fetcher;
    private final ImageCache cache;
    private final Map<String, CompletableFuture<ImageResult>> inFlight = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    private ImagesReader(ImagesReaderConfig config, ImageFetcher fetcher) {
        this.config = config;
        this.fetcher = fetcher;
        this.cache = new ImageCache(config.cacheMaxBytes());
        AtomicInteger number = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                config.maxConcurrency(), config.maxConcurrency(), 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(config.maxConcurrency() * QUEUE_PER_THREAD),
                task -> {
                    Thread thread = new Thread(task, "images-reader-" + number.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
    }

    public static ImagesReader create(ImagesReaderConfig config) {
        return new ImagesReader(config, new LambdaImageFetcher(config));
    }

    /** Uses a custom way to get images. The returned instance closes the fetcher. */
    public static ImagesReader create(ImagesReaderConfig config, ImageFetcher fetcher) {
        return new ImagesReader(config, fetcher);
    }

    /**
     * Returns the body with its images inlined, or the same string if there is nothing to do.
     *
     * @throws ImagesReaderException if the body cannot be processed, or if an image fails and
     *     {@code onFailure} is {@code FAIL}
     */
    public String inlineImages(String requestBody) {
        try {
            return inlineImagesAsync(requestBody).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof ImagesReaderException cause) {
                // Rethrown here so that the stack trace shows the caller, not only a pool thread.
                throw new ImagesReaderException(cause.code(), cause.getMessage(), cause);
            }
            throw e;
        }
    }

    /** Non-blocking variant. The future fails with {@link ImagesReaderException}. */
    public CompletableFuture<String> inlineImagesAsync(String requestBody) {
        try {
            return inline(requestBody);
        } catch (ImagesReaderException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<String> inline(String body) {
        // JSON may spell the key with \\u escapes, so those bodies are parsed as well.
        if (body == null || !(body.contains("image_url") || body.contains("\\u"))) {
            return CompletableFuture.completedFuture(body);
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            e.clearLocation(); // the location quotes the body
            throw new ImagesReaderException(
                    ErrorCode.INVALID_PAYLOAD, "request body is not valid JSON or repeats a key");
        }

        List<ImagePart> parts = new ArrayList<>();
        collect(root.path("messages"), "text", parts);
        collect(root.path("input"), "input_text", parts);
        if (parts.isEmpty()) {
            return CompletableFuture.completedFuture(body);
        }
        if (parts.size() > config.maxImagesPerRequest()) {
            throw new ImagesReaderException(ErrorCode.TOO_MANY_IMAGES,
                    parts.size() + " remote images, the limit is " + config.maxImagesPerRequest());
        }

        Map<String, CompletableFuture<ImageResult>> results = new LinkedHashMap<>();
        for (ImagePart part : parts) {
            results.computeIfAbsent(part.url(), this::load);
        }
        return CompletableFuture.allOf(results.values().toArray(CompletableFuture[]::new))
                // Async: after a timeout this would otherwise run on the JVM's only timer thread.
                .thenApplyAsync(ignored -> {
                    checkSize(body, parts, results);
                    for (int i = 0; i < parts.size(); i++) {
                        apply(parts.get(i), i, results.get(parts.get(i).url()).join());
                    }
                    return serialize(root);
                });
    }

    /** Never fails and always completes within the timeout. */
    private CompletableFuture<ImageResult> load(String url) {
        String scheme = url.substring(0, Math.max(url.indexOf(':'), 0)).toLowerCase(Locale.ROOT);
        if (url.isBlank()) {
            return CompletableFuture.completedFuture(ImageResult.failed(ErrorCode.INVALID_URL, "url is missing"));
        }
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return CompletableFuture.completedFuture(ImageResult.failed(
                    ErrorCode.UNSUPPORTED_SCHEME, "only http, https and data URLs are supported"));
        }
        if (url.length() > config.maxUrlLength()) {
            return CompletableFuture.completedFuture(ImageResult.failed(
                    ErrorCode.INVALID_URL, "url is longer than " + config.maxUrlLength() + " characters"));
        }
        ImageResult cached = cache.get(url);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        CompletableFuture<ImageResult> fetch = inFlight.computeIfAbsent(url, this::startFetch);
        if (fetch == null) {
            return CompletableFuture.completedFuture(
                    ImageResult.failed(ErrorCode.OVERLOADED, "too many images are waiting"));
        }
        // copy(): the shared future must not be completed by one waiter's timeout.
        return fetch.copy()
                .completeOnTimeout(
                        ImageResult.failed(ErrorCode.TIMEOUT, "image was not ready in time"),
                        config.timeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Returns null, which leaves no map entry, if the queue is full or this instance is closed. */
    private CompletableFuture<ImageResult> startFetch(String url) {
        CompletableFuture<ImageResult> future = new CompletableFuture<>();
        long queuedAt = System.nanoTime();
        Runnable task = () -> {
            // Nobody waits any more. Without this, slow URLs of one user would block everyone else.
            if (System.nanoTime() - queuedAt > config.timeout().toNanos()) {
                inFlight.remove(url);
                future.complete(ImageResult.failed(ErrorCode.TIMEOUT, "image was not ready in time"));
                return;
            }
            ImageResult result;
            try {
                result = new ImageResult(fetcher.fetch(url), null);
                cache.put(url, result, config.cacheTtl());
            } catch (ImagesReaderException e) {
                result = new ImageResult(null, e);
                if (e.code() != ErrorCode.LAMBDA_ERROR) { // our own outage says nothing about the URL
                    cache.put(url, result, config.failureCacheTtl());
                }
            } catch (Throwable t) {
                result = new ImageResult(null,
                        new ImagesReaderException(ErrorCode.LAMBDA_ERROR, "unexpected fetcher failure", t));
            }
            inFlight.remove(url);
            future.complete(result);
        };
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            return null;
        }
        return future;
    }

    private void apply(ImagePart part, int index, ImageResult result) {
        if (result.error() == null) {
            part.replaceUrl(result.dataUri());
        } else if (config.onFailure() == OnFailure.REPLACE_WITH_TEXT) {
            part.replaceWithText("[image unavailable: " + result.error().code() + "]");
        } else {
            ImagesReaderException e = result.error();
            throw new ImagesReaderException(e.code(),
                    "image #" + (index + 1) + " (" + host(part.url()) + "): " + e.code() + ": " + e.getMessage(), e);
        }
    }

    private String serialize(JsonNode root) {
        String json;
        try {
            json = JSON.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new ImagesReaderException(ErrorCode.INVALID_PAYLOAD, "request body cannot be written", e);
        }
        return json;
    }

    /** Before anything large is built: one small image URL repeated many times adds up. */
    private void checkSize(
            String body, List<ImagePart> parts, Map<String, CompletableFuture<ImageResult>> results) {
        long size = body.length();
        for (ImagePart part : parts) {
            String dataUri = results.get(part.url()).join().dataUri();
            size += dataUri == null ? 0 : dataUri.length() - part.url().length();
        }
        if (size > config.maxPayloadBytes()) {
            throw new ImagesReaderException(ErrorCode.PAYLOAD_TOO_LARGE, "request body would be " + size
                    + " bytes with images inlined, the limit is " + config.maxPayloadBytes());
        }
    }

    /** For error messages only. */
    private static String host(String url) {
        int start = url.indexOf("://");
        if (start < 0) {
            return "no host";
        }
        String authority = url.substring(start + 3).split("[/?#\\\\]", 2)[0];
        String host = authority.substring(authority.lastIndexOf('@') + 1).replaceAll("[\\p{C}\\p{Z}]", "?");
        return host.length() > 100 ? host.substring(0, 100) + "..." : host;
    }

    // ---- Locating image parts ----

    /**
     * An image part whose URL is not a data URI.
     *
     * @param holder the object with the URL string: {@code image_url} itself, or the part if
     *     {@code image_url} is a plain string (Responses API, and accepted by some gateways for chat)
     * @param textType the type of a text part in the same API
     */
    private record ImagePart(ObjectNode part, ObjectNode holder, String field, String url, String textType) {

        void replaceUrl(String dataUri) {
            holder.put(field, dataUri);
        }

        void replaceWithText(String text) {
            part.removeAll();
            part.put("type", textType).put("text", text);
        }
    }

    /** Goes by the {@code image_url} key alone: a part with a missing or new type is checked too. */
    private static void collect(JsonNode node, String textType, List<ImagePart> parts) {
        if (node instanceof ObjectNode object) {
            JsonNode image = object.get("image_url");
            if (image != null && !image.isNull()) { // an input_image may have a file_id instead
                boolean nested = image instanceof ObjectNode;
                add(object, nested ? (ObjectNode) image : object, nested ? "url" : "image_url", textType, parts);
                return;
            }
        }
        for (JsonNode child : node) {
            collect(child, textType, parts);
        }
    }

    private static void add(
            ObjectNode part, ObjectNode holder, String field, String textType, List<ImagePart> parts) {
        String url = holder.path(field).asText("").strip();
        if (!url.regionMatches(true, 0, "data:", 0, 5)) {
            parts.add(new ImagePart(part, holder, field, url, textType));
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        fetcher.close();
    }
}
