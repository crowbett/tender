package io.github.crowbett.tender.settle;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The client for settle's API: a {@link SettleApi} proxy over a RestClient that fetches and caches a client-credentials
 * token, sends it with every call, and turns error responses into {@link SettleRejectedException} or {@link
 * SettleUnavailableException}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SettleProperties.class)
class SettleClientConfiguration {

    /**
     * Tender calls settle as itself, not on behalf of whoever caused the call, so one token serves merchant requests, the
     * recovery job and the Kafka listener alike.
     */
    private static final Authentication TENDER =
            new AnonymousAuthenticationToken("tender", "tender", AuthorityUtils.createAuthorityList("ROLE_SERVICE"));

    @Bean
    SettleApi settleApi(
            RestClient.Builder builder,
            SettleProperties properties,
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientService authorizedClients,
            JsonMapper json) {
        // Works outside a web request, unlike the servlet manager: the recovery job and the listener have none.
        var manager = new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
        var oauth = new OAuth2ClientHttpRequestInterceptor(manager);
        oauth.setClientRegistrationIdResolver(request -> properties.registrationId());
        oauth.setPrincipalResolver(request -> TENDER);
        // A 401 or 403 from settle drops the cached token, so the next call fetches a fresh one.
        oauth.setAuthorizationFailureHandler(
                OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(authorizedClients));
        SettleErrors errors = new SettleErrors(json);
        RestClient client = builder.baseUrl(properties.baseUrl().toString())
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk()
                        .build(HttpClientSettings.defaults()
                                .withTimeouts(properties.connectTimeout(), properties.readTimeout())))
                .requestInterceptor(oauth)
                .defaultStatusHandler(HttpStatusCode::isError, errors::raise)
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client))
                .build()
                .createClient(SettleApi.class);
    }
}
