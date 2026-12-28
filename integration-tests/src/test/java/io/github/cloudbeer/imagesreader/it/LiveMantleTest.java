package io.github.cloudbeer.imagesreader.it;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import io.github.cloudbeer.imagesreader.ErrorCode;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import io.github.cloudbeer.imagesreader.langchain4j.ImagesReaderHttpClientBuilder;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.bedrock.token.BedrockTokenGenerator;

/**
 * Real images, real model: OpenAI request body, SDK, Lambda handler, bedrock-mantle.
 *
 * <p>IMAGES_READER_FUNCTION selects a deployed function. Without it the same handler code runs locally
 * behind the Invoke API (lambda/local_invoke.py). Needs AWS credentials with access to the model.
 */
@EnabledIfEnvironmentVariable(named = "IMAGES_READER_LIVE", matches = "true")
class LiveMantleTest {

    static final String REGION = System.getenv().getOrDefault("AWS_REGION", "us-west-2");
    static final String BASE_URL = "https://bedrock-mantle." + REGION + ".api.aws/openai/v1";
    static final String MODEL = System.getenv().getOrDefault("IMAGES_READER_MODEL", "openai.gpt-5.6-luna");

    static final String PIG_PNG = "http://httpbin.org/image/png";
    static final String WOLF_JPEG = "https://httpbin.org/image/jpeg";
    static final String FOX_AVIF =
            "https://raw.githubusercontent.com/link-u/avif-sample-images/master/fox.profile0.8bpc.yuv420.avif";

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static String token;
    static Process localFunction;
    static URI localEndpoint;
    static ImagesReader reader;

    @BeforeAll
    static void start() throws Exception {
        try (DefaultCredentialsProvider credentials = DefaultCredentialsProvider.builder().build()) {
            token = BedrockTokenGenerator.builder().region(Region.of(REGION)).credentialsProvider(credentials)
                    .build().getToken();
        }
        if (System.getenv("IMAGES_READER_FUNCTION") == null) {
            File lambda = new File("../lambda");
            localFunction = new ProcessBuilder(".venv/bin/python", "local_invoke.py").directory(lambda)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(localFunction.getInputStream(), StandardCharsets.UTF_8));
            localEndpoint = URI.create(out.readLine().replace("listening on ", ""));
            Thread drain = new Thread(() -> out.lines().forEach(line -> System.out.println("[lambda] " + line)));
            drain.setDaemon(true);
            drain.start();
        }
        reader = ImagesReader.create(config().build());
    }

    @AfterAll
    static void stop() {
        if (reader != null) {
            reader.close();
        }
        if (localFunction != null) {
            localFunction.destroy();
        }
    }

    static ImagesReaderConfig.Builder config() {
        return ImagesReaderConfig.builder().region(REGION).endpointOverride(localEndpoint)
                .functionName(System.getenv().getOrDefault("IMAGES_READER_FUNCTION", "images-reader"));
    }

    static HttpResponse<String> post(String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String payload(String url) {
        return """
                {"model":"%s","max_completion_tokens":300,"messages":[{"role":"user","content":[
                  {"type":"text","text":"Name the main subject of the image in one or two words."},
                  {"type":"image_url","image_url":{"url":"%s"}}]}]}""".formatted(MODEL, url);
    }

    static void assertAnswer(String answer, String pattern) {
        System.out.println("[model] " + answer.replace('\n', ' '));
        assertTrue(answer.toLowerCase(Locale.ROOT).matches("(?s).*(" + pattern + ").*"), answer);
    }

    static String content(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body()).at("/choices/0/message/content").asText();
    }

    @Test
    void mantleItselfRejectsImageUrls() throws Exception {
        assertEquals(400, post("/chat/completions", payload(WOLF_JPEG)).statusCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
        "png-over-http " + PIG_PNG + " pig",
        "jpeg " + WOLF_JPEG + " wolf|coyote|jackal|fox|dog",
        "webp https://httpbin.org/image/webp wolf|coyote|jackal|fox|dog",
        "avif " + FOX_AVIF + " fox",
        "heic https://raw.githubusercontent.com/strukturag/libheif/master/examples/example.heic town|village|city|street|building|house|castle|church",
    })
    void rawPayload(String name, String url, String expected) throws Exception {
        assertAnswer(content(post("/chat/completions", reader.inlineImages(payload(url)))), expected);
    }

    @Test
    void multiTurnPayloadWithSeveralImages() throws Exception {
        String body = """
                {"model":"%s","max_completion_tokens":300,"messages":[
                  {"role":"system","content":"You answer briefly."},
                  {"role":"user","content":[{"type":"text","text":"First image."},
                    {"type":"image_url","image_url":{"url":"%s","detail":"low"}}]},
                  {"role":"assistant","content":"A pig."},
                  {"role":"user","content":[{"type":"text","text":"Name the animal in the first and in the second image."},
                    {"type":"image_url","image_url":{"url":"%s","detail":"high"}}]}]}"""
                .formatted(MODEL, PIG_PNG, FOX_AVIF);
        assertAnswer(content(post("/chat/completions", reader.inlineImages(body))), "pig.*fox");
    }

    @Test
    void rawStreamingPayload() throws Exception {
        String body = payload(PIG_PNG).replaceFirst("\\{", "{\"stream\":true,");
        HttpResponse<String> response = post("/chat/completions", reader.inlineImages(body));
        assertEquals(200, response.statusCode(), response.body());
        StringBuilder text = new StringBuilder();
        for (String line : response.body().split("\n")) {
            if (line.startsWith("data: {")) {
                text.append(JSON.readTree(line.substring(6)).at("/choices/0/delta/content").asText(""));
            }
        }
        assertAnswer(text.toString(), "pig");
    }

    @Test
    void rawResponsesApiPayload() throws Exception {
        String body = """
                {"model":"%s","store":false,"max_output_tokens":300,"input":[{"role":"user","content":[
                  {"type":"input_text","text":"Name the animal in the image."},
                  {"type":"input_image","image_url":"%s"}]}]}""".formatted(MODEL, FOX_AVIF);
        HttpResponse<String> response = post("/responses", reader.inlineImages(body));
        assertEquals(200, response.statusCode(), response.body());
        JsonNode output = JSON.readTree(response.body()).get("output");
        assertAnswer(output.toString(), "fox");
    }

    @Test
    void langChain4j() throws Exception {
        UserMessage message = UserMessage.from(
                TextContent.from("Name the animal in the image."), ImageContent.from(FOX_AVIF));
        OpenAiChatModel model = OpenAiChatModel.builder().baseUrl(BASE_URL).apiKey(token).modelName(MODEL)
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader)).build();
        assertAnswer(model.chat(message).aiMessage().text(), "fox");

        CompletableFuture<String> streamed = new CompletableFuture<>();
        OpenAiStreamingChatModel.builder().baseUrl(BASE_URL).apiKey(token).modelName(MODEL)
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader)).build()
                .chat(ChatRequest.builder().messages(message).build(), new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partial) {}

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        streamed.complete(response.aiMessage().text());
                    }

                    @Override
                    public void onError(Throwable error) {
                        streamed.completeExceptionally(error);
                    }
                });
        assertAnswer(streamed.get(60, TimeUnit.SECONDS), "fox");
    }

    @ParameterizedTest
    @CsvSource({
        "http://169.254.169.254/latest/meta-data/iam/security-credentials/, ADDRESS_BLOCKED",
        "http://127.0.0.1:9001/2018-06-01/runtime/invocation/next, ADDRESS_BLOCKED",
        "https://169.254.169.254.nip.io/x.png, ADDRESS_BLOCKED",
        "https://github.com/link-u/avif-sample-images/raw/master/fox.profile0.8bpc.yuv420.avif, REDIRECT_BLOCKED",
        "https://httpbin.org/html, UNSUPPORTED_FORMAT",
        "https://httpbin.org/status/404, HTTP_STATUS",
        "s3://some-bucket/key.png, UNSUPPORTED_SCHEME",
    })
    void unsafeOrBrokenUrlsNeverReachTheModel(String url, ErrorCode expected) {
        ImagesReaderException e = assertThrows(ImagesReaderException.class, () -> reader.inlineImages(payload(url)));
        assertEquals(expected, e.code(), e.getMessage());
    }

    @Test
    void allowlistIsEnforcedByTheFunction() {
        try (ImagesReader restricted = ImagesReader.create(
                config().allowedDomains("*.githubusercontent.com").build())) {
            assertTrue(restricted.inlineImages(payload(FOX_AVIF)).contains("data:image/"));
            assertEquals(ErrorCode.DOMAIN_NOT_ALLOWED, assertThrows(ImagesReaderException.class,
                    () -> restricted.inlineImages(payload(WOLF_JPEG))).code());
        }
    }
}
