package io.github.dinhductai.hookferry.management.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

/**
 * What a token may do at Management (M1-5). Two kinds of token reach it, both with the audience
 * {@code hookferry-management}:
 *
 * <ul>
 *   <li>a service account's (Ingestion's, Delivery's), whose scope {@code config.read} becomes
 *       {@code SCOPE_config.read};
 *   <li>the operator's, relayed by the BFF, whose realm roles ({@code realm_access.roles}) become {@code ROLE_<role>},
 *       {@code ROLE_hookferry-admin} among them.
 * </ul>
 *
 * A service account has no realm role {@code hookferry-admin}, and the operator's token has no scope
 * {@code config.read}, so neither can call the other's API.
 */
final class TokenAuthorities {

    static final String ROLE_PREFIX = "ROLE_";

    private TokenAuthorities() {}

    static Converter<Jwt, AbstractAuthenticationToken> authentication() {
        JwtGrantedAuthoritiesConverter scopes = new JwtGrantedAuthoritiesConverter();
        return jwt -> {
            List<GrantedAuthority> authorities = new ArrayList<>(scopes.convert(jwt));
            authorities.addAll(realmRoles(jwt));
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        };
    }

    /** The token's realm roles, ignoring anything that is not a list of strings. */
    static List<GrantedAuthority> realmRoles(Jwt jwt) {
        if (jwt.getClaims().get("realm_access") instanceof Map<?, ?> access
                && access.get("roles") instanceof Collection<?> roles) {
            return roles.stream()
                    .filter(String.class::isInstance)
                    .map(role -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + role))
                    .toList();
        }
        return List.of();
    }
}
