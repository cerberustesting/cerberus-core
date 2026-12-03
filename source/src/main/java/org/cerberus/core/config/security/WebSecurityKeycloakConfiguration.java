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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cerberus.core.config.cerberus.Property;
import org.cerberus.core.service.ai.impl.AIMcpClientService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.TokenExchangeOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.DefaultRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequestEntityConverter;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/**
 *
 * @author bcivel
 */
@Configuration
@EnableWebSecurity
@Profile("keycloak")
public class WebSecurityKeycloakConfiguration {

	private static final Logger LOG = LogManager.getLogger(WebSecurityKeycloakConfiguration.class);

	private static String stripTrailingSlash(String url) {
		return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}

	@Bean
	public ClientRegistrationRepository clientRegistrationRepository() {

		String keycloakUrl  = stripTrailingSlash(System.getProperty("org.cerberus.keycloak.url"));
		String realm        = System.getProperty("org.cerberus.keycloak.realm");
		String clientId     = System.getProperty("org.cerberus.keycloak.client");
		String clientSecret = System.getProperty("org.cerberus.keycloak.secret");
		String mcpClientId  = System.getProperty(Property.KEYCLOAKMCPCLIENT);

		String baseUrl = keycloakUrl + "/realms/" + realm + "/protocol/openid-connect";

		ClientRegistration registration =
				ClientRegistration.withRegistrationId(AIMcpClientService.KEYCLOAK_REGISTRATION_ID)
						.clientId(clientId)
						.clientSecret(clientSecret)
						.authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
						.redirectUri("{baseUrl}/login/oauth2/code/keycloak")
						.scope("openid", "profile", "email")
						.authorizationUri(baseUrl + "/auth")
						.tokenUri(baseUrl + "/token")
						.userInfoUri(baseUrl + "/userinfo")
						.jwkSetUri(baseUrl + "/certs")
						.userNameAttributeName("preferred_username")
						.clientName("Keycloak")
						.build();

		// Token-exchange registration : swaps a user's "keycloak" access token (audienced for
		// the interactive login client) for one audienced to the MCP server's expected audience
		// (org.cerberus.keycloak.mcp.audience, see mcpJwtDecoder()), via Keycloak's Standard
		// Token Exchange. Sole consumer is AIMcpClientService — see oAuth2AuthorizedClientManager().
		ClientRegistration mcpRegistration =
				ClientRegistration.withRegistrationId(AIMcpClientService.MCP_REGISTRATION_ID)
						.clientId(mcpClientId)
						.clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
						.authorizationGrantType(AuthorizationGrantType.TOKEN_EXCHANGE)
						.tokenUri(baseUrl + "/token")
						.clientName("Cerberus MCP")
						.build();

		return new InMemoryClientRegistrationRepository(registration, mcpRegistration);
	}

	/**
	 * Indexed by principal name (not by HTTP session, unlike Spring's default
	 * {@code HttpSessionOAuth2AuthorizedClientRepository}) so the user's Keycloak access/refresh
	 * token pair, once stored here at login, can be looked up later from a thread with no HTTP
	 * request in scope — e.g. the AI chat WebSocket handler needing to call the MCP server as
	 * that same user (see AIMcpClientService).
	 *
	 * In-memory : fine for a single-instance deployment, but not shared across a cluster and
	 * lost on restart. A clustered deployment would need a JDBC-backed OAuth2AuthorizedClientService
	 * instead.
	 */
	@Bean
	public OAuth2AuthorizedClientService authorizedClientService(ClientRegistrationRepository clientRegistrationRepository) {
		return new InMemoryOAuth2AuthorizedClientService(clientRegistrationRepository);
	}

	@Bean
	public OAuth2AuthorizedClientManager oAuth2AuthorizedClientManager(
			ClientRegistrationRepository clientRegistrationRepository,
			OAuth2AuthorizedClientService authorizedClientService) {
		// Spring's default refresh-token request only puts client_id in the body when the
		// client authenticates with CLIENT_SECRET_POST — for a public client (NONE, e.g. the
		// "Cerberus" registration above), it sends neither a client_secret nor a client_id,
		// so Keycloak can't identify the caller and rejects the refresh as invalid client
		// credentials. Add client_id unconditionally so public clients can refresh too.
		DefaultRefreshTokenTokenResponseClient refreshTokenResponseClient = new DefaultRefreshTokenTokenResponseClient();
		OAuth2RefreshTokenGrantRequestEntityConverter requestEntityConverter = new OAuth2RefreshTokenGrantRequestEntityConverter();
		requestEntityConverter.addParametersConverter(grantRequest -> {
			MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
			parameters.add(OAuth2ParameterNames.CLIENT_ID, grantRequest.getClientRegistration().getClientId());
			return parameters;
		});
		refreshTokenResponseClient.setRequestEntityConverter(requestEntityConverter);

		// Performs the "keycloak" -> "cerberus-mcp" exchange (see clientRegistrationRepository()).
		// The subject token isn't taken from the current request's principal (there usually isn't
		// one — this runs from the AI chat's WebSocket thread) but re-read from the authorized
		// client already refreshed for AIMcpClientService.KEYCLOAK_REGISTRATION_ID just before this.
		TokenExchangeOAuth2AuthorizedClientProvider tokenExchangeProvider = new TokenExchangeOAuth2AuthorizedClientProvider();
		tokenExchangeProvider.setSubjectTokenResolver(context -> {
			OAuth2AuthorizedClient loginClient = authorizedClientService.loadAuthorizedClient(
					AIMcpClientService.KEYCLOAK_REGISTRATION_ID, context.getPrincipal().getName());
			return loginClient != null ? loginClient.getAccessToken() : null;
		});

		OAuth2AuthorizedClientProvider authorizedClientProvider = OAuth2AuthorizedClientProviderBuilder.builder()
				.authorizationCode()
				.refreshToken(refreshToken -> refreshToken.accessTokenResponseClient(refreshTokenResponseClient))
				.provider(tokenExchangeProvider)
				.build();

		AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
				new AuthorizedClientServiceOAuth2AuthorizedClientManager(clientRegistrationRepository, authorizedClientService);
		manager.setAuthorizedClientProvider(authorizedClientProvider);
		return manager;
	}

	@Bean
	public GrantedAuthoritiesMapper keycloakAuthoritiesMapper() {
		String clientId = System.getProperty("org.cerberus.keycloak.client");
		return authorities -> authorities.stream()
				.flatMap(a -> {
					LOG.debug("[KEYCLOAK ORIGINAL] {} : {}", a.getClass().getSimpleName(), a.getAuthority());

					if (a instanceof OidcUserAuthority oidcAuthority) {
						Map<String, Object> attrs = oidcAuthority.getIdToken().getClaims();
						LOG.debug("[KEYCLOAK ATTRIBUTES OIDC] {}", attrs);
						return extractRoles(attrs, clientId, "");

					} else if (a instanceof OAuth2UserAuthority userAuthority) {
						Map<String, Object> attrs = userAuthority.getAttributes();
						LOG.debug("[KEYCLOAK ATTRIBUTES FALLBACK] {}", attrs);
						return extractRoles(attrs, clientId, " FALLBACK");

					} else {
						return Stream.of(a);
					}
				})
				.peek(a -> LOG.debug("[MAPPED ROLE] {}", a.getAuthority()))
				.collect(Collectors.toSet());
	}

	private Stream<SimpleGrantedAuthority> extractRoles(Map<String, Object> attrs, String clientId, String logSuffix) {
		Collection<SimpleGrantedAuthority> roles = KeycloakRoleMapper.extractRoles(attrs, clientId);
		roles.forEach(r -> LOG.debug("[KEYCLOAK ROLE{}] {}", logSuffix, r.getAuthority()));
		return roles.stream();
	}

	//Ignore static content
	@Bean
	// TODO: Replace AntPathRequestMatcher when Spring Security migration is finalized.
	@SuppressWarnings({"deprecation", "removal"})
	public WebSecurityCustomizer webSecurityCustomizer() {
		return web -> web.ignoring().requestMatchers(
				new AntPathRequestMatcher("/js/**"),
				new AntPathRequestMatcher("/css/**"),
				new AntPathRequestMatcher("/img/**"),
				new AntPathRequestMatcher("/fonts/**"),
				new AntPathRequestMatcher("/favicon.ico"),
				new AntPathRequestMatcher("/webjars/**"),
				new AntPathRequestMatcher("/dependencies/**")
		);
	}

	@Bean
	public JwtDecoder mcpJwtDecoder() {
		String keycloakUrl = stripTrailingSlash(System.getProperty("org.cerberus.keycloak.url"));
		String realm       = System.getProperty("org.cerberus.keycloak.realm");
		// Optional : expected audience the token must be issued for (RFC 8707).
		String audience    = System.getProperty("org.cerberus.keycloak.mcp.audience");

		String issuer    = keycloakUrl + "/realms/" + realm;
		String jwkSetUri = issuer + "/protocol/openid-connect/certs";

		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();

		// Default validators (signature + expiry) + issuer binding, plus audience when configured.
		OAuth2TokenValidator<Jwt> withIssuer = JwtValidators.createDefaultWithIssuer(issuer);
		OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
			if (audience == null || jwt.getAudience().contains(audience)) {
				return OAuth2TokenValidatorResult.success();
			}
			return OAuth2TokenValidatorResult.failure(
					new OAuth2Error("invalid_token", "Required audience '" + audience + "' is missing", null));
		};
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(withIssuer, audienceValidator));

		return decoder;
	}

	@Bean
	public JwtAuthenticationConverter mcpJwtAuthenticationConverter() {
		String clientId = System.getProperty("org.cerberus.keycloak.client");
		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setPrincipalClaimName("preferred_username");
		converter.setJwtGrantedAuthoritiesConverter(jwt ->
				new ArrayList<GrantedAuthority>(KeycloakRoleMapper.extractRoles(jwt.getClaims(), clientId)));
		return converter;
	}

	@Bean
	public JwtDecoder publicApiJwtDecoder() {
		String keycloakUrl = stripTrailingSlash(System.getProperty("org.cerberus.keycloak.url"));
		String realm       = System.getProperty("org.cerberus.keycloak.realm");
		String issuer      = keycloakUrl + "/realms/" + realm;
		String jwkSetUri   = issuer + "/protocol/openid-connect/certs";

		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
		// Default validators (signature + expiry) + issuer binding. Authorization for this
		// path is carried by the caller's standard Cerberus role(s) (see PublicApiRoleFilter),
		// not by an audience restriction, so no audience validator is wired here unlike mcpJwtDecoder().
		decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
		return decoder;
	}

	@Bean
	public JwtAuthenticationConverter publicApiJwtAuthenticationConverter() {
		String clientId = System.getProperty("org.cerberus.keycloak.client");
		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setPrincipalClaimName("preferred_username");
		// Same mapping used for the web login (keycloakAuthoritiesMapper) and /mcp : every realm
		// role on the token becomes a ROLE_* authority. PublicApiRoleFilter then only lets through
		// tokens carrying one of the standard Cerberus roles - no dedicated role is introduced here.
		converter.setJwtGrantedAuthoritiesConverter(jwt ->
				new ArrayList<GrantedAuthority>(KeycloakRoleMapper.extractRoles(jwt.getClaims(), clientId)));
		return converter;
	}

	@Bean
	@Order(0)
	// securityMatcher(RequestMatcher) below deliberately bypasses the MVC-aware
	// PathPatternRequestMatcher that securityMatcher(String...) resolves to by default : that
	// matcher never matched "/api/public/**" against DispatcherServlet-relative requests in this
	// app (see the same concern documented on WebSecurityRules.m()), silently sending every
	// /api/public/** call through the default chain instead. AntPathRequestMatcher is the same
	// matcher WebSecurityRules already uses for this exact pattern.
	@SuppressWarnings({"deprecation", "removal"})
	public SecurityFilterChain publicApiSecurityFilterChain(HttpSecurity http,
			PublicApiRoleFilter publicApiRoleFilter,
			@Qualifier("publicApiJwtDecoder") JwtDecoder publicApiJwtDecoder,
			@Qualifier("publicApiJwtAuthenticationConverter") JwtAuthenticationConverter publicApiJwtAuthenticationConverter) throws Exception {
		http
				.securityMatcher(new OrRequestMatcher(
						new AntPathRequestMatcher("/api/public/**"),
						new AntPathRequestMatcher("/error")))
				.csrf(csrf -> csrf.disable())
				// IF_REQUIRED, not STATELESS : STATELESS installs a NullSecurityContextRepository,
				// which never loads the SecurityContext from the HttpSession. That broke the webapp's
				// own calls to /api/public/** (e.g. TestCaseSimpleCreation.js), which authenticate via
				// the classic session cookie set by the @Order(2) login chain, not a Bearer token.
				// IF_REQUIRED restores the default HttpSessionSecurityContextRepository so an existing
				// session's Authentication is still picked up here, while Bearer/X-API-KEY callers stay
				// unaffected : no session is created for anonymous or JWT-authenticated requests.
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
				// permitAll here on purpose : a request with no Bearer token must still reach
				// the controller so its legacy X-API-KEY check keeps working. Real enforcement
				// for JWT-authenticated calls happens in publicApiRoleFilter below.
				.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
				// Bearer JWT issued by Keycloak, validated against the realm JWK set.
				.oauth2ResourceServer(oauth2 -> oauth2
						.jwt(jwt -> jwt
								.decoder(publicApiJwtDecoder)
								.jwtAuthenticationConverter(publicApiJwtAuthenticationConverter)))
				// Rejects an authenticated JWT carrying none of the standard Cerberus roles; lets
				// anonymous requests through so the controller's X-API-KEY fallback applies.
				.addFilterBefore(publicApiRoleFilter, AuthorizationFilter.class);
		return http.build();
	}

	@Bean
	@Order(1)
	public SecurityFilterChain mcpSecurityFilterChain(HttpSecurity http,
			McpApiKeyAuthFilter mcpApiKeyAuthFilter,
			@Qualifier("mcpJwtDecoder") JwtDecoder mcpJwtDecoder,
			@Qualifier("mcpJwtAuthenticationConverter") JwtAuthenticationConverter mcpJwtAuthenticationConverter) throws Exception {
		http
				.securityMatcher("/mcp", "/mcpdelta/mcp")
				.csrf(csrf -> csrf.disable())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
				// Bearer JWT issued by Keycloak, validated against the realm JWK set.
				.oauth2ResourceServer(oauth2 -> oauth2
						.jwt(jwt -> jwt
								.decoder(mcpJwtDecoder)
								.jwtAuthenticationConverter(mcpJwtAuthenticationConverter)))
				// Runs after Bearer auth so it can reuse the resolved principal, X-API-KEY otherwise.
				.addFilterBefore(mcpApiKeyAuthFilter, AuthorizationFilter.class);
		return http.build();
	}

	@Bean
	@Order(2)
	public SecurityFilterChain securityFilterChain(HttpSecurity http, OAuth2AuthorizedClientService authorizedClientService) throws Exception {

		http.csrf(csrf -> csrf.disable());

		WebSecurityRules.applyRules(http);

		http.oauth2Login(oauth2 -> oauth2
				.defaultSuccessUrl("/Homepage.jsp", false)
				.failureHandler((request, response, exception) -> {
					LOG.warn("[OAUTH2 FAILURE] " + exception.getClass().getName());
					LOG.warn("[OAUTH2 FAILURE] " + exception.getMessage());
					exception.printStackTrace();
					response.sendRedirect("/cerberus_core_war/login?error");
				})
				.userInfoEndpoint(userInfo -> userInfo.userAuthoritiesMapper(keycloakAuthoritiesMapper()))
				// Stores the authorized client (access + refresh token) indexed by principal
				// name instead of the default HTTP-session-scoped repository — see
				// authorizedClientService() above for why.
				.authorizedClientService(authorizedClientService)
		);

		// Closes the Cerberus session, then ends the Keycloak one and comes back to /LoggedOut.jsp (see the handler).
		http.logout(logout -> logout
						.logoutUrl("/Logout.jsp")
						.logoutSuccessHandler(new KeycloakLogoutSuccessHandler(
								System.getProperty("org.cerberus.keycloak.url"),
								System.getProperty("org.cerberus.keycloak.realm"),
								System.getProperty("org.cerberus.keycloak.client"),
								"/LoggedOut.jsp"))
						.permitAll()
		);

		return http.build();
	}
}