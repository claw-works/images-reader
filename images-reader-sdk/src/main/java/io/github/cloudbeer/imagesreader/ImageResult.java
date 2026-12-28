package io.github.cloudbeer.imagesreader;

/** Either a data URI or the reason there is none. */
record ImageResult(String dataUri, ImagesReaderException error) {

    static ImageResult failed(ErrorCode code, String message) {
        return new ImageResult(null, new ImagesReaderException(code, message));
    }

    /** Rough heap use. A failure holds an exception with its stack trace. */
    long size() {
        return dataUri == null ? 2000 : dataUri.length();
    }
}
