package com.bolna.ai.controller;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.nimbusds.jose.JOSEException;
import com.bolna.ai.repository.UserRepository;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {"spring.ai.openai.api-key=test-key", "spring.security.user.password=operator-test"})
@AutoConfigureMockMvc
class OidcSessionTests {
    private static final String CLIENT = "bolna-test";
    private static final RSAKey KEY;
    private static final HttpServer PROVIDER;
    private static final String ISSUER;
    private static final AtomicReference<String> NONCE = new AtomicReference<>();
    private static final AtomicReference<String> PKCE_VERIFIER = new AtomicReference<>();

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("test-key").generate();
            PROVIDER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ISSUER = "http://127.0.0.1:" + PROVIDER.getAddress().getPort();
            PROVIDER.createContext("/keys", exchange ->
                    json(exchange, "{\"keys\":[" + KEY.toPublicJWK().toJSONString() + "]}"));
            PROVIDER.createContext("/.well-known/openid-configuration", exchange -> json(exchange, """
                    {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize","token_endpoint":"%1$s/token",
                     "jwks_uri":"%1$s/keys","response_types_supported":["code"],
                     "subject_types_supported":["public"],"id_token_signing_alg_values_supported":["RS256"]}
                    """.formatted(ISSUER)));
            PROVIDER.createContext("/token", OidcSessionTests::token);
            PROVIDER.start();
        } catch (IOException | JOSEException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @Autowired
    MockMvc http;

    @MockitoBean
    UserRepository users;

    @DynamicPropertySource
    static void oidc(DynamicPropertyRegistry properties) {
        String registration = "spring.security.oauth2.client.registration.test.";
        properties.add(registration + "client-id", () -> CLIENT);
        properties.add(registration + "client-secret", () -> "test-secret");
        properties.add(registration + "client-name", () -> "Test Identity");
        properties.add(registration + "authorization-grant-type", () -> "authorization_code");
        properties.add(registration + "redirect-uri", () -> "{baseUrl}/login/oauth2/code/{registrationId}");
        properties.add(registration + "scope", () -> "openid,profile");
        String provider = "spring.security.oauth2.client.provider.test.";
        properties.add(provider + "issuer-uri", () -> ISSUER);
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
    }

    @Test
    void completedAuthorizationCodeFlowRotatesSessionAndCsrfProtectedLogoutInvalidatesIt() throws Exception {
        var providerRedirect = http.perform(get("/oauth2/authorization/test"))
                .andExpect(status().is3xxRedirection()).andReturn();
        var session = (MockHttpSession) providerRedirect.getRequest().getSession(false);
        assertThat(session).isNotNull();
        String anonymousId = session.getId();
        URI authorization = URI.create(providerRedirect.getResponse().getRedirectedUrl());
        assertThat(authorization.toString()).startsWith(ISSUER + "/authorize?");
        var request = fields(authorization.getRawQuery());
        assertThat(request.get("code_challenge_method")).isEqualTo("S256");
        assertThat(request.get("code_challenge")).isNotBlank();
        NONCE.set(request.get("nonce"));
        assertThat(NONCE.get()).isNotBlank();

        http.perform(get("/login/oauth2/code/test").session(session)
                        .param("code", "signed-login").param("state", request.get("state")))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/call"));
        assertThat(session.getId()).isNotEqualTo(anonymousId);
        assertThat(PKCE_VERIFIER.get()).isNotBlank();
        verify(users).recordSignIn(ISSUER, "user-42", "Example Caller");

        http.perform(get("/session").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issuer").value(ISSUER))
                .andExpect(jsonPath("$.subject").value("user-42"))
                .andExpect(jsonPath("$.displayName").value("Example Caller"))
                .andExpect(jsonPath("$.accessToken").doesNotExist());
        // A signed-in caller still cannot dial out through the operator API.
        http.perform(post("/api/twilio/calls").session(session))
                .andExpect(status().isUnauthorized());

        var page = http.perform(get("/call").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var csrf = Pattern.compile("data-csrf-token=\"([^\"]+)\"").matcher(page);
        assertThat(csrf.find()).isTrue();
        http.perform(post("/logout").session(session)).andExpect(status().isForbidden());
        http.perform(post("/logout").session(session).param("_csrf", csrf.group(1)))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login?logout"));
        assertThat(session.isInvalid()).isTrue();
        http.perform(get("/session")).andExpect(status().isUnauthorized());
    }

    @Test
    void mismatchedOauthStateCannotCreateAnAuthenticatedSession() throws Exception {
        var redirect = http.perform(get("/oauth2/authorization/test"))
                .andExpect(status().is3xxRedirection()).andReturn();
        var session = (MockHttpSession) redirect.getRequest().getSession(false);

        http.perform(get("/login/oauth2/code/test").session(session)
                        .param("code", "signed-login").param("state", "wrong-state"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login?error"));
        http.perform(get("/session").session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void thymeleafRendersConfiguredProviderWithoutCredentials() throws Exception {
        http.perform(get("/login")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/oauth2/authorization/test")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("test-secret"))));
    }

    private static void token(HttpExchange exchange) throws IOException {
        var request = fields(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        if (!"signed-login".equals(request.get("code")) || request.get("code_verifier") == null) {
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
            return;
        }
        PKCE_VERIFIER.set(request.get("code_verifier"));
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject("user-42").audience(List.of(CLIENT))
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(180)))
                .claim("nonce", NONCE.get()).claim("name", "Example Caller").build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
        try {
            jwt.sign(new RSASSASigner(KEY));
            json(exchange, """
                    {"access_token":"unused-token","token_type":"Bearer","expires_in":180,
                     "scope":"openid profile","id_token":"%s"}
                    """.formatted(jwt.serialize()));
        } catch (JOSEException failure) {
            throw new IOException(failure);
        }
    }

    private static Map<String, String> fields(String query) {
        Map<String, String> fields = new HashMap<>();
        for (String field : query.split("&")) {
            var pair = field.split("=", 2);
            fields.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static void json(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
