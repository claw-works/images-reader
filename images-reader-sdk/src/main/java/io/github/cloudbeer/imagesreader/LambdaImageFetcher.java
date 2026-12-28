package io.github.cloudbeer.imagesreader;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.LambdaClientBuilder;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

/** Delegates to the images-reader function, one invocation per image. */
public final class LambdaImageFetcher implements ImageFetcher {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LambdaClient lambda;
    private final String functionName;
    private final List<String> allowedDomains;

    /** Uses the AWS SDK's default credentials chain. */
    public LambdaImageFetcher(ImagesReaderConfig config) {
        this(config, defaultClient(config));
    }

    /** For custom credentials or HTTP settings. Closing this fetcher closes the client. */
    public LambdaImageFetcher(ImagesReaderConfig config, LambdaClient lambda) {
        this.lambda = lambda;
        this.functionName = config.functionName();
        this.allowedDomains = config.allowedDomains();
    }

    private static LambdaClient defaultClient(ImagesReaderConfig config) {
        LambdaClientBuilder builder = LambdaClient.builder()
                // The defaults, 50 connections and 30 seconds, would silently cap these settings.
                .httpClientBuilder(Apache5HttpClient.builder()
                        .maxConnections(config.maxConcurrency())
                        .socketTimeout(config.timeout()))
                .overrideConfiguration(o -> o.apiCallTimeout(config.timeout()));
        if (config.region() != null) {
            builder.region(Region.of(config.region()));
        }
        if (config.endpointOverride() != null) {
            builder.endpointOverride(config.endpointOverride());
        }
        return builder.build();
    }

    @Override
    public String fetch(String url) {
        InvokeResponse response;
        try {
            byte[] event = JSON.writeValueAsBytes(Map.of("url", url, "allowedDomains", allowedDomains));
            response = lambda.invoke(r -> r.functionName(functionName).payload(SdkBytes.fromByteArray(event)));
        } catch (ApiCallTimeoutException e) {
            throw new ImagesReaderException(ErrorCode.TIMEOUT, "function did not answer in time", e);
        } catch (SdkException | JsonProcessingException e) {
            throw new ImagesReaderException(ErrorCode.LAMBDA_ERROR, "function could not be invoked", e);
        }
        if (response.functionError() != null) {
            throw new ImagesReaderException(ErrorCode.FUNCTION_FAILED, "function failed, see its log");
        }
        return parse(response.payload().asByteArrayUnsafe());
    }

    private static String parse(byte[] payload) {
        JsonNode result;
        try {
            result = JSON.readTree(payload);
        } catch (IOException e) {
            throw new ImagesReaderException(ErrorCode.LAMBDA_ERROR, "function returned invalid JSON", e);
        }
        String dataUri = result.path("dataUri").asText("");
        if (result.path("ok").asBoolean() && dataUri.startsWith("data:image/")) {
            return dataUri;
        }
        ErrorCode code;
        try {
            code = ErrorCode.valueOf(result.path("code").asText());
        } catch (IllegalArgumentException e) {
            code = ErrorCode.LAMBDA_ERROR;
        }
        throw new ImagesReaderException(code, result.path("message").asText("unexpected function response"));
    }

    @Override
    public void close() {
        lambda.close();
    }
}
