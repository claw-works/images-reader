package samples;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

/** Works with any HTTP client: pass the OpenAI request body through inlineImages() before sending it. */
public class PlainHttpSample {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String imageUrl = args.length > 0
                ? args[0] : "https://raw.githubusercontent.com/github/explore/main/topics/java/java.png";

        String body = JSON.writeValueAsString(Map.of(
                "model", System.getenv("OPENAI_MODEL"),
                "messages", List.of(Map.of("role", "user", "content", List.of(
                        Map.of("type", "text", "text", "Describe this image in one sentence."),
                        Map.of("type", "image_url", "image_url", Map.of("url", imageUrl)))))));

        ImagesReaderConfig config = ImagesReaderConfig.builder()
                .functionName(System.getenv().getOrDefault("IMAGES_READER_FUNCTION", "images-reader"))
                // .allowedDomains("cdn.example.com", "*.example.org")
                .build();

        // In an application, keep one ImagesReader for its whole lifetime: it caches images.
        try (ImagesReader reader = ImagesReader.create(config)) {
            String inlined = reader.inlineImages(body); // the only extra step

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(System.getenv("OPENAI_BASE_URL") + "/chat/completions"))
                    .header("Authorization", "Bearer " + System.getenv("OPENAI_API_KEY"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(inlined))
                    .build();
            HttpResponse<String> response =
                    HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                System.err.println("Model error " + response.statusCode() + ": " + response.body());
                return;
            }
            System.out.println(JSON.readTree(response.body()).at("/choices/0/message/content").asText());
        } catch (ImagesReaderException e) {
            // e.code() tells why, e.g. HTTP_STATUS for a dead link or ADDRESS_BLOCKED for an internal one.
            System.err.println("Image error " + e.code() + ": " + e.getMessage());
        }
    }
}
