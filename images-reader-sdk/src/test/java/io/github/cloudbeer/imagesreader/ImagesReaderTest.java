package io.github.cloudbeer.imagesreader;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig.OnFailure;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ImagesReaderTest {

    static final ObjectMapper JSON = new ObjectMapper();

    final List<String> fetched = new CopyOnWriteArrayList<>();

    ImagesReader reader(UnaryOperator<ImagesReaderConfig.Builder> settings, ImageFetcher fetcher) {
        return ImagesReader.create(settings.apply(ImagesReaderConfig.builder().functionName("f")).build(), url -> {
            fetched.add(url);
            return fetcher.fetch(url);
        });
    }

    ImagesReader reader() {
        return reader(b -> b, url -> "data:image/png;base64," + url.substring(url.lastIndexOf('/') + 1));
    }

    static ImageFetcher failing(ErrorCode code) {
        return url -> {
            throw new ImagesReaderException(code, "origin returned 403");
        };
    }

    static String chat(String... urls) {
        StringBuilder parts = new StringBuilder("{\"type\":\"text\",\"text\":\"hi\"}");
        for (String url : urls) {
            parts.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"").append(url).append("\",\"detail\":\"high\"}}");
        }
        return "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[" + parts + "]}]}";
    }

    static ImagesReaderException failure(ImagesReader reader, String body) {
        return assertThrows(ImagesReaderException.class, () -> reader.inlineImages(body));
    }

    @Test
    void replacesOnlyRemoteImagesAndKeepsEverythingElse() throws Exception {
        String body = """
                {"model":"m","temperature":0.10,"seed":12345678901234567890,"unknown":{"a":[1,null,true]},
                 "tools":[{"type":"image_url","image_url":{"url":"https://a.com/not-a-message"}}],
                 "messages":[
                  {"role":"system","content":"see \\"image_url\\" https://a.com/text"},
                  {"role":"user","content":[
                    {"type":"text","text":"看图 https://a.com/text"},
                    {"type":"image_url","image_url":{"url":"https://a.com/1","detail":"low"}},
                    {"type":"image_url","image_url":{"url":"DATA:image/png;base64,AAAA"}},
                    {"type":"image_url","image_url":"HTTP://a.com/2"}]}]}""";
        String expected = body.replace("https://a.com/1", "data:image/png;base64,1")
                .replace("HTTP://a.com/2", "data:image/png;base64,2");
        String actual = reader().inlineImages(body);
        assertEquals(JSON.readTree(expected), JSON.readTree(actual));
        assertTrue(actual.contains("\"temperature\":0.10") && actual.contains("12345678901234567890"));
        assertEquals(2, fetched.size());
    }

    @Test
    void responsesApiAndToolOutputs() throws Exception {
        JsonNode input = JSON.readTree(reader().inlineImages("""
                {"input":[
                  {"role":"user","content":[{"type":"input_image","image_url":"https://a.com/1"},
                                            {"type":"input_image","file_id":"file-1"}]},
                  {"type":"function_call_output","call_id":"c","output":[
                    {"type":"input_image","image_url":"https://a.com/2"}]}]}""")).get("input");
        assertEquals("data:image/png;base64,1", input.at("/0/content/0/image_url").asText());
        assertEquals("file-1", input.at("/0/content/1/file_id").asText());
        assertEquals("data:image/png;base64,2", input.at("/1/output/0/image_url").asText());
    }

    @Test
    void returnsTheSameStringWhenThereIsNothingToDo() {
        for (String body : List.of("not json", "{\"messages\":[]}", chat("data:image/png;base64,AA"),
                "{\"messages\":[{\"content\":\"\\\"image_url\\\"\"}]}")) {
            assertSame(body, reader().inlineImages(body));
        }
        assertNull(reader().inlineImages(null));
    }

    @ParameterizedTest
    @CsvSource({"s3://bucket/key,UNSUPPORTED_SCHEME", "file:///etc/passwd,UNSUPPORTED_SCHEME",
        "iVBORw0KGgo=,UNSUPPORTED_SCHEME", "'',INVALID_URL"})
    void otherSchemesNeverReachTheFetcher(String url, ErrorCode expected) {
        assertEquals(expected, failure(reader(), chat(url)).code());
        assertTrue(fetched.isEmpty());
    }

    @Test
    void limits() {
        assertEquals(ErrorCode.INVALID_URL, failure(reader(), chat("https://a.com/" + "x".repeat(5000))).code());
        assertEquals(ErrorCode.TOO_MANY_IMAGES, failure(
                reader(b -> b.maxImagesPerRequest(1), url -> "data:image/png;base64,"), chat("http://a/1", "http://a/2")).code());
        assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, failure(
                reader(b -> b.maxPayloadBytes(1000), url -> "data:image/png;base64," + "A".repeat(1000)), chat("http://a/1")).code());
        assertEquals(ErrorCode.INVALID_PAYLOAD, failure(reader(), "{\"image_url\"").code());
    }

    @Test
    void errorNamesTheImageButNotItsSignature() {
        ImagesReaderException e = failure(
                reader(b -> b, failing(ErrorCode.HTTP_STATUS)), chat("https://u:p@a.com/secret-path?X-Amz-Signature=abc"));
        assertEquals(ErrorCode.HTTP_STATUS, e.code());
        assertEquals("image #1 (a.com): HTTP_STATUS: origin returned 403", e.getMessage());
    }

    @Test
    void failedImageCanBecomeText() throws Exception {
        ImagesReader reader = reader(b -> b.onFailure(OnFailure.REPLACE_WITH_TEXT), failing(ErrorCode.HTTP_STATUS));
        JsonNode part = JSON.readTree(reader.inlineImages(chat("https://a.com/1"))).at("/messages/0/content/1");
        assertEquals(JSON.readTree("{\"type\":\"text\",\"text\":\"[image unavailable: HTTP_STATUS]\"}"), part);
        JsonNode input = JSON.readTree(reader.inlineImages(
                "{\"input\":[{\"content\":[{\"type\":\"input_image\",\"image_url\":\"https://a.com/1\"}]}]}"));
        assertEquals("input_text", input.at("/input/0/content/0/type").asText());
    }

    @Test
    void repeatedUrlsAreFetchedOnce() {
        ImagesReader reader = reader();
        String body = chat("https://a.com/1", "https://a.com/1", "https://a.com/2");
        assertEquals(reader.inlineImages(body), reader.inlineImages(body));
        assertEquals(2, fetched.size());
    }

    @Test
    void failuresAreCachedExceptOurOwn() {
        ImagesReader broken = reader(b -> b, failing(ErrorCode.HTTP_STATUS));
        failure(broken, chat("https://a.com/1"));
        failure(broken, chat("https://a.com/1"));
        assertEquals(1, fetched.size());

        fetched.clear();
        ImagesReader outage = reader(b -> b, failing(ErrorCode.LAMBDA_ERROR));
        failure(outage, chat("https://a.com/1"));
        failure(outage, chat("https://a.com/1"));
        assertEquals(2, fetched.size());
    }

    @Test
    void cacheExpiresAndIsBounded() throws Exception {
        ImagesReader shortLived = reader(b -> b.cacheTtl(Duration.ofMillis(20)), url -> "data:image/png;base64,");
        shortLived.inlineImages(chat("https://a.com/1"));
        Thread.sleep(40);
        shortLived.inlineImages(chat("https://a.com/1"));
        assertEquals(2, fetched.size());

        fetched.clear();
        ImagesReader small = reader(b -> b.cacheMaxBytes(2500), url -> "data:image/png;base64," + "A".repeat(1000));
        for (String url : List.of("http://a/1", "http://a/2", "http://a/1", "http://a/3", "http://a/1", "http://a/2")) {
            small.inlineImages(chat(url));
        }
        assertEquals(List.of("http://a/1", "http://a/2", "http://a/3", "http://a/2"), fetched);
    }

    @Test
    void concurrentRequestsShareOneFetch() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ImagesReader reader = reader(b -> b.cacheMaxBytes(0), url -> {
            await(release);
            return "data:image/png;base64,";
        });
        List<CompletableFuture<String>> all = List.of(
                reader.inlineImagesAsync(chat("https://a.com/1")), reader.inlineImagesAsync(chat("https://a.com/1")));
        assertFalse(all.get(0).isDone());
        release.countDown();
        all.forEach(CompletableFuture::join);
        assertEquals(1, fetched.size());
    }

    @Test
    void timeoutOfOneWaiterDoesNotLoseTheFetch() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ImagesReader reader = reader(b -> b.timeout(Duration.ofMillis(100)), url -> {
            await(release);
            return "data:image/png;base64,";
        });
        assertEquals(ErrorCode.TIMEOUT, failure(reader, chat("https://a.com/1")).code());
        CompletableFuture<String> second = reader.inlineImagesAsync(chat("https://a.com/1"));
        release.countDown();
        assertTrue(second.join().contains("data:image/png"));
        assertEquals(1, fetched.size());
    }

    @Test
    void bodyMayAlreadyContainAHugeInlineImage() {
        String huge = "data:image/png;base64," + "A".repeat(21_000_000);
        String out = reader().inlineImages(chat(huge, "https://a.com/1"));
        assertTrue(out.contains(huge) && out.contains("data:image/png;base64,1\""));
    }

    @Test
    void abandonedDownloadsAreSkipped() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ImagesReader reader = reader(b -> b.maxConcurrency(1).timeout(Duration.ofMillis(100)), url -> {
            await(release);
            return "data:image/png;base64,";
        });
        assertEquals(ErrorCode.TIMEOUT, failure(reader, chat("http://a/1", "http://a/2", "http://a/3")).code());
        release.countDown();
        reader.inlineImages(chat("http://a/4"));
        assertEquals(List.of("http://a/1", "http://a/4"), fetched);
    }

    @Test
    void fullQueueFailsFast() {
        CountDownLatch release = new CountDownLatch(1);
        ImagesReader reader = reader(b -> b.maxConcurrency(1), url -> {
            await(release);
            return "data:image/png;base64,";
        });
        List<CompletableFuture<String>> waiting = new ArrayList<>();
        for (int i = 0; i < 21; i++) { // one running, 20 queued
            waiting.add(reader.inlineImagesAsync(chat("http://a/" + i)));
            while (fetched.isEmpty()) {
                Thread.onSpinWait();
            }
        }
        assertEquals(ErrorCode.OVERLOADED, failure(reader, chat("http://a/new")).code());
        release.countDown();
        waiting.forEach(CompletableFuture::join);
        assertTrue(reader.inlineImages(chat("http://a/new")).contains("data:image/png"));
    }

    @Test
    void repeatedLargeImageIsRejectedBeforeItIsExpanded() {
        String large = "data:image/png;base64," + "A".repeat(4_000_000);
        ImagesReader reader = reader(b -> b, url -> large);
        String body = chat(Collections.nCopies(20, "http://a/1").toArray(String[]::new));
        reader.inlineImages(chat("http://a/1"));
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getTotalThreadAllocatedBytes();
        assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, failure(reader, body).code());
        assertTrue(threads.getTotalThreadAllocatedBytes() - before < 10_000_000);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"messages\":[{\"content\":[{\"type\":\"image\\u005furl\",\"image\\u005furl\":{\"url\":\"s3://b/k\"}}]}]}",
        "{\"messages\":[{\"content\":[{\"image_url\":{\"url\":\"s3://b/k\"}}]}]}",
        "{\"input\":[{\"type\":\"computer_call_output\",\"output\":{\"type\":\"computer_screenshot\",\"image_url\":\"s3://b/k\"}}]}"})
    void unusualSpellingsCannotHideAUrl(String body) {
        assertEquals(ErrorCode.UNSUPPORTED_SCHEME, failure(reader(), body).code());
    }

    @Test
    void duplicateKeysAreRejected() {
        assertEquals(ErrorCode.INVALID_PAYLOAD, failure(reader(), "{\"messages\":[{\"content\":[{\"image_url\":"
                + "{\"url\":\"s3://b/k\",\"url\":\"data:image/png;base64,\"}}]}]}").code());
    }

    @Test
    void errorMessageStaysOnOneLine() {
        String message = failure(reader(b -> b, failing(ErrorCode.INVALID_URL)), chat("https://a\\nFAKE LOG/x")).getMessage();
        assertTrue(message.startsWith("image #1 (a?FAKE?LOG)"), message);
    }

    static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
