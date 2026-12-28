package io.github.cloudbeer.imagesreader.langchain4j;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import io.github.cloudbeer.imagesreader.ImagesReader;
import java.time.Duration;
import java.util.Objects;

/**
 * Adds image inlining to any langchain4j model that takes an {@code httpClientBuilder}:
 *
 * <pre>{@code
 * OpenAiChatModel.builder()
 *     .httpClientBuilder(new ImagesReaderHttpClientBuilder(imagesReader))
 *     ...
 * }</pre>
 */
public final class ImagesReaderHttpClientBuilder implements HttpClientBuilder {

    private final ImagesReader reader;
    private final HttpClientBuilder delegate;

    /** Wraps the HTTP client langchain4j would pick by itself. */
    public ImagesReaderHttpClientBuilder(ImagesReader reader) {
        this(reader, HttpClientBuilderLoader.loadHttpClientBuilder());
    }

    public ImagesReaderHttpClientBuilder(ImagesReader reader, HttpClientBuilder delegate) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public Duration connectTimeout() {
        return delegate.connectTimeout();
    }

    @Override
    public HttpClientBuilder connectTimeout(Duration timeout) {
        delegate.connectTimeout(timeout);
        return this;
    }

    @Override
    public Duration readTimeout() {
        return delegate.readTimeout();
    }

    @Override
    public HttpClientBuilder readTimeout(Duration timeout) {
        delegate.readTimeout(timeout);
        return this;
    }

    @Override
    public HttpClient build() {
        return new ImagesReaderHttpClient(reader, delegate.build());
    }
}
