package io.github.cloudbeer.imagesreader;

/** Messages never contain a URL's path or query, because presigned URLs carry a signature there. */
public class ImagesReaderException extends RuntimeException {

    private final ErrorCode code;

    public ImagesReaderException(ErrorCode code, String message) {
        this(code, message, null);
    }

    public ImagesReaderException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
