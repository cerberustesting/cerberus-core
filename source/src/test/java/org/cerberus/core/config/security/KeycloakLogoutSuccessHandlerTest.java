/**
 * Cerberus Copyright (C) 2013 - 2026 cerberustesting
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This file is part of Cerberus.
 *
 * Cerberus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Cerberus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Cerberus.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.cerberus.core.config.security;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One logout URL has to work with Keycloak 8 (redirect_uri) and 18+ (id_token_hint + post_logout_redirect_uri).
 */
class KeycloakLogoutSuccessHandlerTest {

    private static final String LOGGED_OUT = "https%3A%2F%2Fben4.app.cerberus-testing.com%2FLoggedOut.jsp";

    private static final String LOGGED_OUT_URL = "https://ben4.app.cerberus-testing.com/LoggedOut.jsp";

    private Authentication oidcAuthentication(String idToken) {
        OidcIdToken token = new OidcIdToken(idToken, Instant.now(), Instant.now().plusSeconds(300), Map.of("sub", "alice"));
        DefaultOidcUser user = new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_USER")), token);
        return new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities());
    }

    @Test
    void sendsTheParametersOfEveryKeycloakGeneration() {
        KeycloakLogoutSuccessHandler handler = new KeycloakLogoutSuccessHandler(
                "https://auth.app.cerberus-testing.com/auth/", "R-ben4", "cerberus", "/LoggedOut.jsp");

        String url = handler.buildLogoutUrl(LOGGED_OUT_URL, oidcAuthentication("aaa.bbb.ccc"));

        assertTrue(url.startsWith("https://auth.app.cerberus-testing.com/auth/realms/R-ben4/protocol/openid-connect/logout?"), url);
        assertTrue(url.contains("id_token_hint=aaa.bbb.ccc"), url);
        assertTrue(url.contains("client_id=cerberus"), url);
        assertTrue(url.contains("post_logout_redirect_uri=" + LOGGED_OUT), url);
        assertTrue(url.contains("redirect_uri=" + LOGGED_OUT), url);
    }

    @Test
    void withoutTokenTheSessionCannotBeIdentifiedButTheUserIsStillSentBack() {
        KeycloakLogoutSuccessHandler handler = new KeycloakLogoutSuccessHandler(
                "https://auth.app.cerberus-testing.com/auth", "R-ben4", "cerberus", "/LoggedOut.jsp");

        String url = handler.buildLogoutUrl(LOGGED_OUT_URL, null);

        assertFalse(url.contains("id_token_hint"), url);
        assertTrue(url.contains("post_logout_redirect_uri=" + LOGGED_OUT), url);
    }

    @Test
    void theUrlHasExactlyTheExpectedShape() {
        KeycloakLogoutSuccessHandler handler = new KeycloakLogoutSuccessHandler("https://kc.example/auth", "r", "c", "/LoggedOut.jsp");

        assertEquals("https://kc.example/auth/realms/r/protocol/openid-connect/logout?client_id=c"
                + "&post_logout_redirect_uri=" + LOGGED_OUT + "&redirect_uri=" + LOGGED_OUT,
                handler.buildLogoutUrl(LOGGED_OUT_URL, null));
    }
}
