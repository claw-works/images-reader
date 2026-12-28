package io.github.cloudbeer.imagesreader.spring;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.model.chat.ChatModel;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.ImagesReaderConfig;
import io.github.cloudbeer.imagesreader.langchain4j.ImagesReaderHttpClientBuilder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

class ImagesReaderAutoConfigurationTest {

    static final String INLINED = "data:image/png;base64,INLINED";

    final List<String> bodies = new CopyOnWriteArrayList<>();
    HttpServer server;
    String baseUrl;

    @EnableAutoConfiguration
    static class App {}

    @Configuration
    static class FakeReader {
        @Bean
        ImagesReader imagesReader() {
            return ImagesReader.create(ImagesReaderConfig.builder().functionName("f").build(), url -> INLINED);
        }
    }

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] answer = "{\"id\":\"1\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(App.class);
    }

    @Test
    void inactiveWithoutFunctionName() {
        runner().run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(ImagesReader.class).isEmpty());
            assertTrue(context.getBeansOfType(ImagesReaderClientHttpRequestInterceptor.class).isEmpty());
        });
    }

    @Test
    void createsTheReaderFromProperties() {
        runner().withPropertyValues("images-reader.function-name=fn", "images-reader.region=us-west-2",
                        "images-reader.allowed-domains=a.com,*.b.com", "images-reader.on-failure=replace-with-text",
                        "images-reader.timeout-seconds=5")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(ImagesReader.class));
                    ImagesReaderConfig c = context.getBean(ImagesReaderProperties.class).toConfig();
                    assertEquals(List.of("a.com", "*.b.com"), c.allowedDomains());
                    assertEquals(ImagesReaderConfig.OnFailure.REPLACE_WITH_TEXT, c.onFailure());
                    assertEquals(Duration.ofSeconds(5), c.timeout());
                    assertEquals(20, c.maxImagesPerRequest());
                });
    }

    @Test
    void langChain4jStarterNeedsNoCode() {
        runner().withUserConfiguration(FakeReader.class)
                .withPropertyValues("images-reader.function-name=fn",
                        "langchain4j.open-ai.chat-model.base-url=" + baseUrl,
                        "langchain4j.open-ai.chat-model.api-key=k", "langchain4j.open-ai.chat-model.model-name=m")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(ImagesReaderHttpClientBuilder.class, context.getBean(HttpClientBuilder.class));
                    String answer = context.getBean(ChatModel.class)
                            .chat(UserMessage.from(ImageContent.from("https://a.com/x.png"))).aiMessage().text();
                    assertEquals("ok", answer);
                    assertTrue(bodies.get(0).contains(INLINED));
                });
    }

    @Test
    void langChain4jIntegrationCanBeDisabled() {
        runner().withUserConfiguration(FakeReader.class)
                .withPropertyValues("images-reader.function-name=fn", "images-reader.langchain4j.enabled=false",
                        "langchain4j.open-ai.chat-model.api-key=k")
                .run(context -> assertFalse(
                        context.getBean(HttpClientBuilder.class) instanceof ImagesReaderHttpClientBuilder));
    }

    @Test
    void restClientInterceptor() {
        runner().withUserConfiguration(FakeReader.class).withPropertyValues("images-reader.function-name=fn")
                .run(context -> {
                    RestClient client = RestClient.builder()
                            .requestInterceptor(context.getBean(ImagesReaderClientHttpRequestInterceptor.class))
                            .build();
                    client.post().uri(baseUrl + "/chat/completions").contentType(MediaType.APPLICATION_JSON)
                            .body(("{\"messages\":[{\"content\":[{\"type\":\"text\",\"text\":\"看图\"},{\"type\":\"image_url\","
                                    + "\"image_url\":{\"url\":\"https://a.com/x.png\"}}]}]}").getBytes(StandardCharsets.UTF_8))
                            .retrieve().toBodilessEntity();
                    assertTrue(bodies.get(0).contains(INLINED) && bodies.get(0).endsWith("}") && bodies.get(0).contains("看图"));
                });
    }
}
