package io.github.cloudbeer.imagesreader.spring;

import io.github.cloudbeer.imagesreader.ImagesReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/**
 * Inlines images in OpenAI requests sent with Spring's {@code RestClient} or {@code RestTemplate}. Add
 * it to the clients that call the model:
 * {@code RestClient.builder().requestInterceptor(imagesReaderInterceptor)}.
 */
public class ImagesReaderClientHttpRequestInterceptor implements ClientHttpRequestInterceptor {

    private final ImagesReader reader;

    public ImagesReaderClientHttpRequestInterceptor(ImagesReader reader) {
        this.reader = reader;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        String original = new String(body, StandardCharsets.UTF_8);
        String inlined = reader.inlineImages(original);
        if (inlined.equals(original)) {
            return execution.execute(request, body);
        }
        byte[] bytes = inlined.getBytes(StandardCharsets.UTF_8);
        HttpHeaders headers = request.getHeaders();
        if (headers.getContentLength() >= 0) {
            headers.setContentLength(bytes.length);
        }
        return execution.execute(request, bytes);
    }
}
