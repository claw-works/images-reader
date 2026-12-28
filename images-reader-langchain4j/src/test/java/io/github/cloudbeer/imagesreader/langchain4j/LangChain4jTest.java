package io.github.cloudbeer.imagesreader.langchain4j;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import io.github.cloudbeer.imagesreader.ErrorCode;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LangChain4jTest {

    final List<String> bodies = new CopyOnWriteArrayList<>();
    final AtomicInteger fetches = new AtomicInteger();
    HttpServer server;
    String baseUrl;

    final ImagesReader reader = ImagesReader.create(
            ImagesReaderConfig.builder().functionName("f").cacheMaxBytes(0).build(), url -> {
                fetches.incrementAndGet();
                if (url.endsWith("missing.png")) {
                    throw new ImagesReaderException(ErrorCode.HTTP_STATUS, "origin returned 404");
                }
                return "data:image/png;base64,INLINED";
            });

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            boolean stream = body.replace(" ", "").contains("\"stream\":true");
            String answer = stream
                    ? "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    : "{\"id\":\"1\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void stop() {
        server.stop(0);
        reader.close();
    }

    static UserMessage image(String url) {
        return UserMessage.from(TextContent.from("what is it?"), ImageContent.from(url));
    }

    void assertInlined() {
        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).contains("data:image/png;base64,INLINED"), bodies.get(0));
        assertFalse(bodies.get(0).contains("https://"));
    }

    OpenAiChatModel model() {
        return OpenAiChatModel.builder().baseUrl(baseUrl).apiKey("k").modelName("m")
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader)).build();
    }

    CompletableFuture<String> stream(String url) {
        CompletableFuture<String> answer = new CompletableFuture<>();
        OpenAiStreamingChatModel.builder().baseUrl(baseUrl).apiKey("k").modelName("m")
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader)).build()
                .chat(ChatRequest.builder().messages(image(url)).build(), new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partial) {}

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        answer.complete(response.aiMessage().text());
                    }

                    @Override
                    public void onError(Throwable error) {
                        answer.completeExceptionally(error);
                    }
                });
        return answer;
    }

    @Test
    void chatModel() {
        assertEquals("ok", model().chat(image("https://a.com/x.png")).aiMessage().text());
        assertInlined();
    }

    @Test
    void streamingChatModel() throws Exception {
        assertEquals("ok", stream("https://a.com/x.png").get(5, TimeUnit.SECONDS));
        assertInlined();
    }

    @Test
    void badImageIsNotRetriedAndTheModelIsNotCalled() {
        InvalidRequestException e = assertThrows(
                InvalidRequestException.class, () -> model().chat(image("https://a.com/missing.png")));
        assertEquals(ErrorCode.HTTP_STATUS, assertInstanceOf(ImagesReaderException.class, e.getCause()).code());
        assertEquals(1, fetches.get());
        assertTrue(bodies.isEmpty());
    }

    @Test
    void streamingErrorArrivesAtTheHandler() {
        ExecutionException e = assertThrows(
                ExecutionException.class, () -> stream("https://a.com/missing.png").get(5, TimeUnit.SECONDS));
        assertInstanceOf(InvalidRequestException.class, e.getCause());
        assertTrue(bodies.isEmpty());
    }

    HttpRequest request(String url, boolean stream) {
        return HttpRequest.builder().method(HttpMethod.POST).url(baseUrl + "/chat/completions")
                .addHeader("Content-Type", "application/json")
                .body("{\"stream\":" + stream + ",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image_url\","
                        + "\"image_url\":{\"url\":\"" + url + "\"}}]}]}")
                .build();
    }

    @Test
    void executeAsync() {
        HttpClient client = new ImagesReaderHttpClientBuilder(reader).build();
        assertTrue(client.executeAsync(request("https://a.com/x.png", false)).join().body().contains("ok"));
        assertInlined();
        CompletionException e = assertThrows(CompletionException.class,
                () -> client.executeAsync(request("https://a.com/missing.png", false)).join());
        assertInstanceOf(InvalidRequestException.class, e.getCause());
    }

    @Test
    void publisher() throws Exception {
        HttpClient client = new ImagesReaderHttpClientBuilder(reader).build();
        assertFalse(collect(client.stream(request("https://a.com/x.png", true))).get(5, TimeUnit.SECONDS).isEmpty());
        assertInlined();
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> collect(client.stream(request("https://a.com/missing.png", true))).get(5, TimeUnit.SECONDS));
        assertInstanceOf(InvalidRequestException.class, e.getCause());
    }

    static CompletableFuture<List<HttpStreamingEvent>> collect(Flow.Publisher<HttpStreamingEvent> publisher) {
        CompletableFuture<List<HttpStreamingEvent>> done = new CompletableFuture<>();
        List<HttpStreamingEvent> events = new CopyOnWriteArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(HttpStreamingEvent event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable error) {
                done.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                done.complete(events);
            }
        });
        return done;
    }
}
