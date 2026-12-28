package io.github.cloudbeer.imagesreader;

/** Turns an http(s) URL into a {@code data:image/...;base64,...} URI. Must be thread-safe. */
@FunctionalInterface
public interface ImageFetcher extends AutoCloseable {

    /** @throws ImagesReaderException if the image cannot be delivered */
    String fetch(String url);

    @Override
    default void close() {}
}
