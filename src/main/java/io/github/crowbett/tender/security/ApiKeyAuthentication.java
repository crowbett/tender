package io.github.crowbett.tender.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.authentication.AuthenticationConverter;

/** An API key presented as {@code Authorization: Bearer tk_...}: unchecked as read, then resolved to its caller. */
final class ApiKeyAuthentication extends AbstractAuthenticationToken {

    private static final String BEARER = "Bearer ";

    private final @Nullable String key;
    private final @Nullable Caller caller;

    private ApiKeyAuthentication(String key) {
        super(List.of());
        this.key = key;
        this.caller = null;
    }

    private ApiKeyAuthentication(Caller caller) {
        super(List.of(new SimpleGrantedAuthority("ROLE_" + caller.role())));
        this.key = null;
        this.caller = caller;
        setAuthenticated(true);
    }

    @Override
    public @Nullable Object getCredentials() {
        return key;
    }

    @Override
    public @Nullable Object getPrincipal() {
        return caller;
    }

    /** Reads a bearer API key; requests without one stay anonymous, and authorization then refuses them. */
    static final class Converter implements AuthenticationConverter {

        @Override
        public @Nullable Authentication convert(HttpServletRequest request) {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
                return null;
            }
            return new ApiKeyAuthentication(header.substring(BEARER.length()).strip());
        }
    }

    /** Resolves a presented key to its caller, or fails as bad credentials. */
    static final class Provider implements AuthenticationProvider {

        private final ApiKeys keys;

        Provider(ApiKeys keys) {
            this.keys = keys;
        }

        @Override
        public Authentication authenticate(Authentication authentication) {
            String key = String.valueOf(authentication.getCredentials());
            return keys.authenticate(key)
                    .map(ApiKeyAuthentication::new)
                    .orElseThrow(() -> new BadCredentialsException("unknown or revoked API key"));
        }

        @Override
        public boolean supports(Class<?> authentication) {
            return ApiKeyAuthentication.class.isAssignableFrom(authentication);
        }
    }
}
