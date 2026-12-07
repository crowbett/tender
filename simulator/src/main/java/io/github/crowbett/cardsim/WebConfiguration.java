package io.github.crowbett.cardsim;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** The merchant API needs the API key as a bearer token; the test controls under {@code /sim} are open. */
@Configuration(proxyBeanMethods = false)
class WebConfiguration implements WebMvcConfigurer {

    private final CardsimProperties properties;

    WebConfiguration(CardsimProperties properties) {
        this.properties = properties;
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        byte[] expected = ("Bearer " + properties.apiKey()).getBytes(StandardCharsets.UTF_8);
        registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
                        if (header != null
                                && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
                            return true;
                        }
                        throw new CardsimException(HttpStatus.UNAUTHORIZED, "unauthenticated", "Missing or wrong key");
                    }
                })
                .addPathPatterns("/v1/**");
    }
}
