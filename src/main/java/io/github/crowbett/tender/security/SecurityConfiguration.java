package io.github.crowbett.tender.security;

import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;
import org.springframework.security.web.authentication.AuthenticationFilter;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

/**
 * API-key authentication for every API route. Operators manage merchants and customers; merchants make payments.
 * Anything not listed is denied, so a new endpoint is closed until it is added here.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http, ApiKeys keys, ProblemDetailsSecurityHandler problems) {
        AuthenticationFilter apiKeys = new AuthenticationFilter(
                new ProviderManager(new ApiKeyAuthentication.Provider(keys)), new ApiKeyAuthentication.Converter());
        apiKeys.setSuccessHandler((request, response, authentication) -> {});
        apiKeys.setFailureHandler(new AuthenticationEntryPointFailureHandler(problems));

        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .addFilterBefore(apiKeys, BasicAuthenticationFilter.class)
                .exceptionHandling(
                        errors -> errors.authenticationEntryPoint(problems).accessDeniedHandler(problems))
                .authorizeHttpRequests(requests -> requests.requestMatchers(EndpointRequest.to("health", "info"))
                        .permitAll()
                        // The provider signs its callbacks instead of sending a key; the endpoint checks the signature.
                        .requestMatchers(HttpMethod.POST, "/api/v1/provider/callbacks")
                        .permitAll()
                        .requestMatchers("/api/v1/merchants", "/api/v1/merchants/**")
                        .hasRole(Caller.OPERATOR)
                        .requestMatchers("/api/v1/customers", "/api/v1/customers/**")
                        .hasRole(Caller.OPERATOR)
                        .requestMatchers(
                                "/api/v1/settlement-files",
                                "/api/v1/settlement-files/**",
                                "/api/v1/settlement-discrepancies",
                                "/api/v1/settlement-discrepancies/**",
                                "/api/v1/reconciliation/**")
                        .hasRole(Caller.OPERATOR)
                        .requestMatchers(
                                "/api/v1/webhook-endpoint", "/api/v1/webhook-events", "/api/v1/webhook-events/**")
                        .hasRole(Caller.MERCHANT)
                        .requestMatchers(HttpMethod.GET, "/api/v1/payments/**", "/api/v1/payouts")
                        .hasRole(Caller.MERCHANT)
                        .requestMatchers(HttpMethod.POST, "/api/v1/payments", "/api/v1/payments/**")
                        .hasRole(Caller.MERCHANT)
                        .anyRequest()
                        .denyAll())
                .build();
    }
}
