package com.bolna.ai.config;

import com.bolna.ai.repository.UserRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.dao.DataAccessException;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;

@Configuration
class BrowserSecurity {
    @Bean
    SecurityFilterChain browser(HttpSecurity http, ObjectProvider<ClientRegistrationRepository> clients,
            ObjectProvider<UserRepository> users)
            throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var callPage = paths.matcher(HttpMethod.GET, "/call");
        var login = new LoginUrlAuthenticationEntryPoint("/login");
        var cache = new HttpSessionRequestCache();
        cache.setRequestMatcher(callPage);

        http.authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/login", "/ui/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/oauth2/authorization/*", "/login/oauth2/code/*").permitAll()
                        .requestMatchers("/call", "/call/**", "/session").hasAuthority("OIDC_USER")
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) -> {
                            if (callPage.matches(request)) {
                                login.commence(request, response, failure);
                            } else {
                                response.setStatus(HttpStatus.UNAUTHORIZED.value());
                            }
                        }))
                .requestCache(requests -> requests.requestCache(cache))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                        .sessionFixation(fixation -> fixation.changeSessionId()))
                .headers(headers -> headers
                        .contentSecurityPolicy(policy -> policy.policyDirectives("default-src 'self'; "
                                + "media-src 'self' blob:; base-uri 'none'; frame-ancestors 'none'; "
                                + "object-src 'none'; form-action 'self'"))
                        .permissionsPolicyHeader(policy -> policy.policy("microphone=(self), camera=()")))
                .logout(logout -> logout.logoutSuccessUrl("/login?logout").deleteCookies("BOLNA_SESSION"));

        var registration = clients.getIfAvailable();
        if (registration != null) {
            var resolver = new DefaultOAuth2AuthorizationRequestResolver(registration, "/oauth2/authorization");
            resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
            var oidc = new OidcUserService();
            http.oauth2Login(oauth -> oauth.loginPage("/login")
                    .authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(resolver))
                    .userInfoEndpoint(endpoint -> endpoint.oidcUserService(request -> {
                        var user = oidc.loadUser(request);
                        var repository = users.getIfAvailable();
                        if (repository != null) {
                            try {
                                repository.recordSignIn(user.getIssuer().toString(), user.getSubject(),
                                        user.getFullName());
                            } catch (DataAccessException failure) {
                                LoggerFactory.getLogger(BrowserSecurity.class).error(
                                        "Could not persist the signed-in user ({})",
                                        failure.getClass().getSimpleName());
                                throw new OAuth2AuthenticationException(new OAuth2Error("user_persistence_failed"));
                            }
                        }
                        return user;
                    }))
                    .authorizedClientRepository(new SignInOnlyClients())
                    .defaultSuccessUrl("/call")
                    .failureUrl("/login?error"));
        }
        return http.build();
    }

    // Sign-in only: the application does not call external APIs on behalf of the user.
    private static final class SignInOnlyClients implements OAuth2AuthorizedClientRepository {
        @Override
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String id, Authentication principal,
                HttpServletRequest request) {
            return null;
        }

        @Override
        public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal,
                HttpServletRequest request, HttpServletResponse response) {
        }

        @Override
        public void removeAuthorizedClient(String id, Authentication principal,
                HttpServletRequest request, HttpServletResponse response) {
        }
    }
}
