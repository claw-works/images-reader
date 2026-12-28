package io.github.cloudbeer.imagesreader.spring;

import dev.langchain4j.http.client.HttpClientBuilder;
import io.github.cloudbeer.imagesreader.ImagesReader;
import io.github.cloudbeer.imagesreader.langchain4j.ImagesReaderHttpClientBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;

/** Active once {@code images-reader.function-name} is set. */
@AutoConfiguration
@ConditionalOnProperty("images-reader.function-name")
@EnableConfigurationProperties(ImagesReaderProperties.class)
public class ImagesReaderAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    ImagesReader imagesReader(ImagesReaderProperties properties) {
        return ImagesReader.create(properties.toConfig());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(ClientHttpRequestInterceptor.class)
    static class SpringWeb {

        @Bean
        @ConditionalOnMissingBean
        ImagesReaderClientHttpRequestInterceptor imagesReaderInterceptor(ImagesReader reader) {
            return new ImagesReaderClientHttpRequestInterceptor(reader);
        }
    }

    /**
     * langchain4j's starters create one {@code HttpClientBuilder} bean per model and offer no customizer,
     * so the beans are wrapped. Bodies without OpenAI image parts pass through unchanged.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HttpClientBuilder.class)
    @ConditionalOnProperty(name = "images-reader.langchain4j.enabled", matchIfMissing = true)
    static class LangChain4j {

        @Bean
        static BeanPostProcessor imagesReaderHttpClientBuilderPostProcessor(ObjectProvider<ImagesReader> reader) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof HttpClientBuilder builder && !(bean instanceof ImagesReaderHttpClientBuilder)
                            ? new ImagesReaderHttpClientBuilder(reader.getObject(), builder)
                            : bean;
                }
            };
        }
    }
}
