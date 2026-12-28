package io.github.cloudbeer.imagesreader;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class ImagesReaderConfigTest {

    @Test
    void fromProperties() {
        Properties p = new Properties();
        p.setProperty("images-reader.function-name", "fn");
        p.setProperty("images-reader.region", "us-west-2");
        p.setProperty("images-reader.allowed-domains", "a.com, *.b.com,");
        p.setProperty("images-reader.on-failure", "replace-with-text");
        p.setProperty("images-reader.timeout-seconds", "7");
        ImagesReaderConfig c = ImagesReaderConfig.fromProperties(p);
        assertEquals("fn", c.functionName());
        assertEquals(List.of("a.com", "*.b.com"), c.allowedDomains());
        assertEquals(ImagesReaderConfig.OnFailure.REPLACE_WITH_TEXT, c.onFailure());
        assertEquals(Duration.ofSeconds(7), c.timeout());
        assertEquals(4096, c.maxUrlLength());
    }

    @Test
    void invalidSettings() {
        assertThrows(IllegalArgumentException.class, () -> ImagesReaderConfig.fromProperties(new Properties()));
        Properties p = new Properties();
        p.setProperty("images-reader.max-concurrency", "many");
        Exception e = assertThrows(IllegalArgumentException.class, () -> ImagesReaderConfig.fromProperties(p));
        assertTrue(e.getMessage().contains("images-reader.max-concurrency"));
    }
}
