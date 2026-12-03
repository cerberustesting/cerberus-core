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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Ends the Keycloak (SSO) session once the Cerberus session is closed, then brings the browser back to
 * {@code /LoggedOut.jsp}.
 *
 * <p>The logout URL carries the parameters of every Keycloak generation at once, because each one ignores what it does
 * not know and no version detection is needed:
 * <ul>
 * <li>{@code id_token_hint}: identifies the session to end. Without it Keycloak 18+ shows a "Do you want to log out?"
 * page and the user stays signed in until they confirm;</li>
 * <li>{@code post_logout_redirect_uri} (+ {@code client_id}): where Keycloak 18+ sends the browser back. The address
 * must be listed in the client's "Valid post logout redirect URIs";</li>
 * <li>{@code redirect_uri}: the same address for Keycloak 17 and older (e.g. 8.x), which ignore the previous one and
 * check it against the client's "Valid redirect URIs". Keycloak 18+ ignores it.</li>
 * </ul>
 */
public class KeycloakLogoutSuccessHandler implements LogoutSuccessHandler {

    private static final Logger LOG = LogManager.getLogger(KeycloakLogoutSuccessHandler.class);

    private final String logoutEndpoint;
    private final String clientId;
    private final String loggedOutPath;

    /**
     * @param keycloakUrl base URL of Keycloak, up to the {@code /auth} path if there is one
     * @param realm realm name
     * @param clientId OIDC client of this Cerberus instance
     * @param loggedOutPath path, within the application, where the browser lands after the logout
     */
    public KeycloakLogoutSuccessHandler(String keycloakUrl, String realm, String clientId, String loggedOutPath) {
        String base = keycloakUrl != null && keycloakUrl.endsWith("/") ? keycloakUrl.substring(0, keycloakUrl.length() - 1) : keycloakUrl;
        this.logoutEndpoint = base + "/realms/" + realm + "/protocol/openid-connect/logout";
        this.clientId = clientId;
        this.loggedOutPath = loggedOutPath;
    }

    @Override
    public void onLogoutSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication) throws IOException {
        // Absolute address of the page shown after the logout; the scheme and host come from the request (the reverse
        // proxy headers are applied by the container).
        String loggedOutUrl = ServletUriComponentsBuilder.fromContextPath(request).path(loggedOutPath).build().toUriString();
        response.sendRedirect(buildLogoutUrl(loggedOutUrl, authentication));
    }

    String buildLogoutUrl(String loggedOutUrl, Authentication authentication) {
        Map<String, String> values = new HashMap<>();
        values.put("clientId", clientId);
        values.put("redirectUri", loggedOutUrl);

        UriComponentsBuilder url = UriComponentsBuilder.fromUriString(logoutEndpoint);
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser oidcUser && oidcUser.getIdToken() != null) {
            url.queryParam("id_token_hint", "{idToken}");
            values.put("idToken", oidcUser.getIdToken().getTokenValue());
        } else {
            // Session already expired: Keycloak will ask for a confirmation, this is the best we can do.
            LOG.debug("No ID token available for the Keycloak logout.");
        }
        url.queryParam("client_id", "{clientId}")
                .queryParam("post_logout_redirect_uri", "{redirectUri}")
                .queryParam("redirect_uri", "{redirectUri}");
        return url.encode().buildAndExpand(values).toUriString();
    }
}
