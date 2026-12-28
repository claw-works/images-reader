package io.github.cloudbeer.imagesreader;

/** Why an image, or a whole payload, could not be processed. */
public enum ErrorCode {
    /** The payload is not JSON. */
    INVALID_PAYLOAD,
    /** The payload has more remote images than {@code maxImagesPerRequest}. */
    TOO_MANY_IMAGES,
    /** The payload would exceed {@code maxPayloadBytes} once the images are inlined. */
    PAYLOAD_TOO_LARGE,

    INVALID_URL,
    /** Not http, https or data. */
    UNSUPPORTED_SCHEME,
    DOMAIN_NOT_ALLOWED,
    /** The host resolves to an internal address, or the port is not allowed. */
    ADDRESS_BLOCKED,
    REDIRECT_BLOCKED,
    DNS_FAILED,
    /** The origin answered with something other than 200, e.g. an expired presigned URL. */
    HTTP_STATUS,
    FETCH_FAILED,
    TOO_LARGE,
    UNSUPPORTED_FORMAT,
    TOO_MANY_PIXELS,
    DECODE_FAILED,

    TIMEOUT,
    /** The function crashed or ran out of time on this image. */
    FUNCTION_FAILED,
    /** The function could not be invoked, e.g. missing permission or throttling. */
    LAMBDA_ERROR(true),
    /** Too many images are already waiting in this application. */
    OVERLOADED(true);

    private final boolean retryable;

    ErrorCode() {
        this(false);
    }

    ErrorCode(boolean retryable) {
        this.retryable = retryable;
    }

    /** Whether repeating the same call right away makes sense. */
    public boolean isRetryable() {
        return retryable;
    }
}
