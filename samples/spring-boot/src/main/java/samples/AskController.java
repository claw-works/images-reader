package samples;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.cloudbeer.imagesreader.ImagesReaderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AskController {

    record Question(String question, List<String> images) {}

    private final ChatModel model;

    AskController(ChatModel model) {
        this.model = model;
    }

    @PostMapping("/ask")
    Map<String, String> ask(@RequestBody Question question) {
        List<Content> contents = new ArrayList<>();
        contents.add(TextContent.from(question.question()));
        for (String url : question.images()) {
            contents.add(ImageContent.from(url)); // the user's URL, unchanged
        }
        return Map.of("answer", model.chat(UserMessage.from(contents)).aiMessage().text());
    }

    /** Tells the user which image is the problem. The message never contains the full URL. */
    @ExceptionHandler
    ResponseEntity<Map<String, String>> imageError(InvalidRequestException e) {
        if (e.getCause() instanceof ImagesReaderException image) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", image.code().name(), "message", image.getMessage()));
        }
        throw e;
    }
}
