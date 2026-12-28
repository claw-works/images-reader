package io.github.cloudbeer.imagesreader;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;

/** The real AWS client against a fake Invoke API. */
class LambdaImageFetcherTest {

    final AtomicInteger invocations = new AtomicInteger();
    final ExecutorService threads = Executors.newCachedThreadPool();
    HttpServer server;
    ImagesReader reader;
    volatile int status = 200;
    volatile boolean crash;
    volatile String answer;
    volatile String event;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/2015-03-31/functions/fn/invocations", exchange -> {
            invocations.incrementAndGet();
            event = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (crash) {
                exchange.getResponseHeaders().add("X-Amz-Function-Error", "Unhandled");
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.setExecutor(threads);
        server.start();
        ImagesReaderConfig config = ImagesReaderConfig.builder().functionName("fn").allowedDomains("*.a.com").build();
        reader = ImagesReader.create(config, new LambdaImageFetcher(config, LambdaClient.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .build()));
    }

    @AfterEach
    void stop() {
        reader.close();
        server.stop(0);
        threads.shutdownNow();
    }

    ErrorCode failure() {
        return ImagesReaderTest.failure(reader, ImagesReaderTest.chat("https://x.a.com/1")).code();
    }

    @Test
    void success() {
        answer = "{\"ok\":true,\"dataUri\":\"data:image/png;base64,AA\"}";
        assertTrue(reader.inlineImages(ImagesReaderTest.chat("https://x.a.com/1")).contains("data:image/png;base64,AA"));
        assertTrue(event.contains("\"url\":\"https://x.a.com/1\"") && event.contains("\"allowedDomains\":[\"*.a.com\"]"));
    }

    @Test
    void codeFromTheFunction() {
        answer = "{\"ok\":false,\"code\":\"ADDRESS_BLOCKED\",\"message\":\"m\"}";
        assertEquals(ErrorCode.ADDRESS_BLOCKED, failure());
        for (String unexpected : new String[] {
            "{\"ok\":false,\"code\":\"NEW\"}", "null", "{\"ok\":true,\"dataUri\":\"https://evil\"}", "not json"}) {
            answer = unexpected;
            assertEquals(ErrorCode.LAMBDA_ERROR, ImagesReaderTest.failure(
                    reader, ImagesReaderTest.chat("https://x.a.com/" + unexpected.hashCode())).code());
        }
    }

    @Test
    void aCrashingImageIsNotTriedAgain() {
        crash = true;
        answer = "{\"errorType\":\"Sandbox.Timedout\"}";
        assertEquals(ErrorCode.FUNCTION_FAILED, failure());
        assertEquals(ErrorCode.FUNCTION_FAILED, failure());
        assertEquals(1, invocations.get());
        assertFalse(ErrorCode.FUNCTION_FAILED.isRetryable());
    }

    @Test
    void maxConcurrencyIsNotCappedByTheConnectionPool() {
        int parallel = 60;
        CountDownLatch allArrived = new CountDownLatch(parallel);
        server.createContext("/2015-03-31/functions/parallel/invocations", exchange -> {
            exchange.getRequestBody().readAllBytes();
            allArrived.countDown();
            ImagesReaderTest.await(allArrived);
            byte[] bytes = "{\"ok\":true,\"dataUri\":\"data:image/png;base64,AA\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        System.setProperty("aws.accessKeyId", "test");
        System.setProperty("aws.secretAccessKey", "test");
        try (ImagesReader parallelReader = ImagesReader.create(ImagesReaderConfig.builder()
                .functionName("parallel").region("us-east-1").timeout(Duration.ofSeconds(5))
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .maxConcurrency(parallel).maxImagesPerRequest(parallel).build())) {
            String[] urls = IntStream.range(0, parallel).mapToObj(i -> "http://a/" + i).toArray(String[]::new);
            assertTrue(parallelReader.inlineImages(ImagesReaderTest.chat(urls)).contains("data:image/png"));
        } finally {
            System.clearProperty("aws.accessKeyId");
            System.clearProperty("aws.secretAccessKey");
        }
    }

    @Test
    void missingPermission() {
        status = 403;
        answer = "{\"message\":\"User arn:aws:iam::123:role/x is not authorized\"}";
        ImagesReaderException e = ImagesReaderTest.failure(reader, ImagesReaderTest.chat("https://x.a.com/1"));
        assertEquals(ErrorCode.LAMBDA_ERROR, e.code());
        assertFalse(e.getMessage().contains("arn:"));
    }
}
