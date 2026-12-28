package samples;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import io.github.cloudbeer.imagesreader.langchain4j.ImagesReaderHttpClientBuilder;
import java.util.concurrent.CompletableFuture;

/** The only change to existing langchain4j code is the httpClientBuilder line. */
public class LangChain4jSample {

    public static void main(String[] args) {
        String imageUrl = args.length > 0
                ? args[0] : "https://raw.githubusercontent.com/github/explore/main/topics/java/java.png";
        UserMessage message = UserMessage.from(
                TextContent.from("Describe this image in one sentence."), ImageContent.from(imageUrl));

        ImagesReaderConfig config = ImagesReaderConfig.builder()
                .functionName(System.getenv().getOrDefault("IMAGES_READER_FUNCTION", "images-reader"))
                .build();

        // One ImagesReader serves all models. Keep it for the lifetime of the application.
        try (ImagesReader reader = ImagesReader.create(config)) {
            System.out.println("Sync:   " + chat(reader, message));
            System.out.print("Stream: ");
            stream(reader, message).join();
        } catch (InvalidRequestException e) {
            if (e.getCause() instanceof ImagesReaderException image) {
                System.err.println("Image error " + image.code() + ": " + image.getMessage());
            } else {
                throw e;
            }
        }
    }

    private static String chat(ImagesReader reader, UserMessage message) {
        ChatModel model = OpenAiChatModel.builder()
                .baseUrl(System.getenv("OPENAI_BASE_URL"))
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .modelName(System.getenv("OPENAI_MODEL"))
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader))
                .build();
        return model.chat(message).aiMessage().text();
    }

    private static CompletableFuture<Void> stream(ImagesReader reader, UserMessage message) {
        StreamingChatModel model = OpenAiStreamingChatModel.builder()
                .baseUrl(System.getenv("OPENAI_BASE_URL"))
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .modelName(System.getenv("OPENAI_MODEL"))
                .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader))
                .build();

        CompletableFuture<Void> done = new CompletableFuture<>();
        model.chat(ChatRequest.builder().messages(message).build(), new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String text) {
                System.out.print(text);
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                System.out.println();
                done.complete(null);
            }

            @Override
            public void onError(Throwable error) { // image errors arrive here as well
                done.completeExceptionally(error);
            }
        });
        return done;
    }
}
