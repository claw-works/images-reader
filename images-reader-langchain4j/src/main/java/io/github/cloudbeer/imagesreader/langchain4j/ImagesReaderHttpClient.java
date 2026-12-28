package io.github.cloudbeer.imagesreader.langchain4j;

import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.function.Function;

/**
 * Inlines images in the request body, then delegates. langchain4j logs requests before they get here,
 * so its request log shows the original URLs instead of megabytes of base64.
 *
 * <p>{@code executeAsync} and {@code stream} do not exist in older langchain4j versions, which simply
 * never call them.
 */
final class ImagesReaderHttpClient implements HttpClient {

    private final ImagesReader reader;
    private final HttpClient delegate;

    ImagesReaderHttpClient(ImagesReader reader, HttpClient delegate) {
        this.reader = reader;
        this.delegate = delegate;
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        return delegate.execute(inline(request));
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventListener listener) {
        HttpRequest inlined = inlineOrNotify(request, listener);
        if (inlined != null) {
            delegate.execute(inlined, listener);
        }
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        HttpRequest inlined = inlineOrNotify(request, listener);
        if (inlined != null) {
            delegate.execute(inlined, parser, listener);
        }
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        CompletableFuture<SuccessfulHttpResponse> result = new CompletableFuture<>();
        reader.inlineImagesAsync(request.body())
                .thenCompose(body -> {
                    CompletableFuture<SuccessfulHttpResponse> call = delegate.executeAsync(withBody(request, body));
                    result.whenComplete((response, error) -> {
                        if (result.isCancelled()) {
                            call.cancel(true);
                        }
                    });
                    return call;
                })
                .whenComplete((response, error) -> {
                    if (error == null) {
                        result.complete(response);
                    } else {
                        result.completeExceptionally(translate(error));
                    }
                });
        return result;
    }

    @Override
    public Publisher<HttpStreamingEvent> stream(HttpRequest request) {
        return inlineThenStream(request, delegate::stream);
    }

    @Override
    public Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        return inlineThenStream(request, inlined -> delegate.stream(inlined, parser));
    }

    private Publisher<HttpStreamingEvent> inlineThenStream(
            HttpRequest request, Function<HttpRequest, Publisher<HttpStreamingEvent>> call) {
        return subscriber -> reader.inlineImagesAsync(request.body()).whenComplete((body, error) -> {
            if (error != null) {
                fail(subscriber, translate(error));
                return;
            }
            Publisher<HttpStreamingEvent> events;
            try {
                events = call.apply(withBody(request, body));
            } catch (RuntimeException e) {
                fail(subscriber, e);
                return;
            }
            events.subscribe(subscriber);
        });
    }

    private static void fail(Subscriber<? super HttpStreamingEvent> subscriber, Throwable error) {
        subscriber.onSubscribe(new Subscription() {
            @Override
            public void request(long n) {}

            @Override
            public void cancel() {}
        });
        subscriber.onError(error);
    }

    /** Streaming callers expect failures on the listener, not as an exception. */
    private HttpRequest inlineOrNotify(HttpRequest request, ServerSentEventListener listener) {
        try {
            return inline(request);
        } catch (RuntimeException e) {
            listener.onError(e);
            return null;
        }
    }

    private HttpRequest inline(HttpRequest request) {
        try {
            return withBody(request, reader.inlineImages(request.body()));
        } catch (ImagesReaderException e) {
            throw translate(e);
        }
    }

    private static HttpRequest withBody(HttpRequest request, String body) {
        if (body == null || body.equals(request.body())) { // form data has no body
            return request;
        }
        return HttpRequest.builder()
                .method(request.method())
                .url(request.url())
                .headers(request.headers())
                .body(body)
                .build();
    }

    /** langchain4j retries everything but NonRetriableException, and a bad URL will not get better. */
    private static RuntimeException translate(Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof ImagesReaderException e && !e.code().isRetryable()) {
            return new InvalidRequestException(e.getMessage(), e);
        }
        return cause instanceof RuntimeException e ? e : new CompletionException(cause);
    }
}
