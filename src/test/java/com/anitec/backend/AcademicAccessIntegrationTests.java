package com.anitec.backend;

import com.anitec.backend.identity.domain.AccountRepository;
import com.anitec.backend.shared.infrastructure.StagingSecurityEnvironmentPostProcessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class AcademicAccessIntegrationTests {
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    private static ConfigurableApplicationContext context;
    private static AccountRepository accounts;
    private static ObjectMapper mapper;
    private static int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        context = new SpringApplication(AnitecApplication.class).run(
                "--spring.profiles.active=prod,academic", "--server.port=0", "--logging.level.root=ERROR",
                "--logging.level.com.anitec.backend=ERROR",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--jwt.secret=" + StagingAccessGateTests.key(),
                "--identity.sessions.recovery-key=" + StagingAccessGateTests.key(),
                "--email.delivery.mode=disabled", "--email.delivery.worker-enabled=false",
                "--springdoc.swagger-ui.persist-authorization=true");
        port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        accounts = context.getBean(AccountRepository.class);
        mapper = context.getBean(ObjectMapper.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) context.close();
    }

    private HttpResponse<String> call(String method, String path, Object body, String jwt) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        if (jwt != null) builder.header("Authorization", "Bearer " + jwt);
        return http.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return mapper.readTree(response.body());
    }

    @Test
    void docsPublicAndBearerTryItOutConfiguredWithoutPersistentTokens() throws Exception {
        var redirect = call("GET", "/api-docs/", null, null);
        assertThat(redirect.statusCode()).isEqualTo(302);
        assertThat(redirect.headers().firstValue("Location").orElse("")).endsWith("/swagger-ui/index.html");
        for (String asset : new String[]{"index.html", "swagger-ui.css", "swagger-ui-bundle.js", "swagger-initializer.js"}) {
            assertThat(call("GET", "/swagger-ui/" + asset, null, null).statusCode()).isEqualTo(200);
        }
        var config = json(call("GET", "/v3/api-docs/swagger-config", null, null));
        assertThat(config.path("persistAuthorization").asBoolean()).isFalse();
        assertThat(config.path("url").asText()).isEqualTo("/v3/api-docs");
        var api = json(call("GET", "/v3/api-docs", null, null));
        assertThat(api.at("/components/securitySchemes/bearerAuth/scheme").asText()).isEqualTo("bearer");
        assertThat(api.at("/servers/0/url").asText()).isEqualTo("/");
        var operation = api.at("/paths/~1api~1v1~1visits~1{visitId}~1schedule/patch");
        assertThat(operation.path("tags").get(0).asText()).isEqualTo("Veterinary Care");
        assertThat(operation.path("security").get(0).has("bearerAuth")).isTrue();
        assertThat(call("GET", "/api/v1/account/me", null, null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/actuator/env", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void academicRegistrationOtpRolesAndRevocationUseNormalContractsWithoutTheGate() throws Exception {
        for (String role : new String[]{"GANADERO", "VETERINARIO"}) {
            String email = UUID.randomUUID() + "@example.invalid";
            String password = "Qa-" + UUID.randomUUID() + "aA1!";
            var credentials = Map.of("email", email, "password", password);
            var registration = call("POST", "/api/v1/auth/register",
                    Map.of("name", "Persona", "lastName", "QA", "role", role, "email", email, "password", password), null);
            assertThat(registration.statusCode()).isEqualTo(201);
            assertThat(call("POST", "/api/v1/auth/login", credentials, null).statusCode()).isEqualTo(401);
            var account = accounts.findByEmail(email).orElseThrow();
            assertThat(call("POST", "/api/v1/auth/verify",
                    Map.of("email", email, "code", TestVerificationCodes.code(account)), null).statusCode()).isEqualTo(200);
            var login = call("POST", "/api/v1/auth/login", credentials, null);
            assertThat(login.statusCode()).isEqualTo(200);
            var session = json(login).path("data");
            String jwt = session.path("accessToken").asText();
            assertThat(call("GET", "/api/v1/visits", null, jwt).statusCode())
                    .isEqualTo(role.equals("VETERINARIO") ? 200 : 403);
            assertThat(call("GET", "/api/v1/visits/upcoming", null, jwt).statusCode())
                    .isEqualTo(role.equals("GANADERO") ? 200 : 403);
            assertThat(call("POST", "/api/v1/auth/logout",
                    Map.of("refreshToken", session.path("refreshToken").asText()), null).statusCode()).isEqualTo(200);
            assertThat(call("GET", "/api/v1/account/me", null, jwt).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void resendHasAnAcademicLimitAndIgnoresClientForwardedAddresses() throws Exception {
        for (int i = 0; i < 5; i++) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/resend-code"))
                    .header("Content-Type", "application/json").header("X-Forwarded-For", "192.0.2." + (i + 1))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"nobody@example.invalid\"}")).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(i < 4 ? 202 : 429);
            if (i == 4) {
                assertThat(response.headers().firstValue("Retry-After")).isPresent();
                assertThat(json(response).path("errorCode").asText()).isEqualTo("ACADEMIC_RATE_LIMIT");
            }
        }
    }

    @Test
    void academicProfileCannotOpenAStagingOrNonProductionDeployment() {
        var policy = new StagingSecurityEnvironmentPostProcessor();
        for (String[] profiles : new String[][]{{"academic"}, {"prod", "staging", "academic"},
                {"prod", "dev", "academic"}, {"prod", "test", "academic"}}) {
            var environment = new MockEnvironment();
            environment.setActiveProfiles(profiles);
            assertThatThrownBy(() -> policy.postProcessEnvironment(environment, null))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
