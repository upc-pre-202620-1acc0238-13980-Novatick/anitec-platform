package com.anitec.backend;

import com.anitec.backend.identity.domain.AccountRepository;
import com.anitec.backend.care.domain.CareRecord;
import com.anitec.backend.care.application.CareService;
import com.anitec.backend.care.domain.CareRecordRepository;
import com.anitec.backend.shared.domain.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Diagnostic regressions against US07-US09, US12-US13 and US18.
 * Preserves the diagnostic cases and verifies the authorized production corrections.
 * Each visit/control now permits at most one associated attention, including concurrent requests.
 */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"resend.api-key=", "payments.simulation-enabled=false"})
class VeterinaryCareRegressionTests {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired AccountRepository accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired CareRecordRepository records;
    @Autowired CareService careService;
    @Autowired PlatformTransactionManager transactions;
    private final HttpClient http = HttpClient.newHttpClient();

    record Response(int status, JsonNode body) {
        JsonNode data() { return body.path("data"); }
    }

    // Tokens remain only in memory; never include sessions in assertion diagnostics.
    private static class User {
        String email;
        String token;
    }

    private static class Scenario {
        User farmer;
        User vet;
        String linkId;
        String animalId;
    }

    private Response call(String method, String path, Object payload, User user) {
        try {
            var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                    .header("Content-Type", "application/json");
            if (user != null) builder.header("Authorization", "Bearer " + user.token);
            builder.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)));
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body().isBlank()
                    ? mapper.createObjectNode() : mapper.readTree(response.body()));
        } catch (Exception failure) {
            throw new IllegalStateException("HTTP " + method + " " + path + " failed", failure);
        }
    }

    private String createdId(Response response) {
        assertThat(response.status()).isEqualTo(201);
        return response.data().path("id").asText();
    }

    private User user(String role) {
        var user = new User();
        user.email = "care-" + UUID.randomUUID() + "@example.invalid";
        String password = "Test-" + UUID.randomUUID() + "aA1!";
        assertThat(call("POST", "/auth/register", Map.of("name", "Care", "lastName", "Test",
                "email", user.email, "password", password, "role", role), null).status()).isEqualTo(201);
        String code = TestVerificationCodes.code(accounts.findByEmail(user.email).orElseThrow());
        assertThat(call("POST", "/auth/verify", Map.of("email", user.email, "code", code), null)
                .status()).isEqualTo(200);
        var login = call("POST", "/auth/login", Map.of("email", user.email, "password", password), null);
        assertThat(login.status()).isEqualTo(200);
        user.token = login.data().path("accessToken").asText();
        return user;
    }

    private String link(User farmer, User vet) {
        var invitation = call("POST", "/invitations", Map.of("vetEmail", vet.email), farmer);
        assertThat(invitation.status()).isEqualTo(201);
        String invitationId = invitation.data().path("invitationId").asText();
        assertThat(call("PUT", "/invitations/" + invitationId + "/respond",
                Map.of("action", "ACCEPT"), vet).status()).isEqualTo(200);
        var links = call("GET", "/vet-links", null, vet);
        assertThat(links.status()).isEqualTo(200);
        return links.data().path("links").get(0).path("linkId").asText();
    }

    private Scenario scenario() {
        var scenario = new Scenario();
        scenario.farmer = user("GANADERO");
        scenario.vet = user("VETERINARIO");
        scenario.linkId = link(scenario.farmer, scenario.vet);
        String farm = createdId(call("POST", "/farms", Map.of("name", "Disposable test farm"), scenario.farmer));
        var species = call("GET", "/species", null, scenario.farmer);
        assertThat(species.status()).isEqualTo(200);
        scenario.animalId = createdId(call("POST", "/animals", Map.of("farmId", farm,
                "speciesId", species.data().get(0).path("id").asText(), "code", "CARE-1",
                "sex", "HEMBRA", "name", "Clinical test animal"), scenario.farmer));
        return scenario;
    }

    private String visit(Scenario scenario) {
        return createdId(call("POST", "/visits/schedule", Map.of("animalId", scenario.animalId,
                "scheduledAt", Instant.now().plusSeconds(86400).toString(), "reason", "Evaluation"), scenario.vet));
    }

    private Map<String, Object> attention(Scenario scenario, String visitId) {
        var payload = new HashMap<String, Object>();
        payload.put("animalId", scenario.animalId);
        payload.put("title", "Clinical evaluation");
        payload.put("description", "Evaluation performed; stable condition");
        payload.put("attentionDate", LocalDate.now(ZoneOffset.UTC).minusDays(1).toString());
        if (visitId != null) payload.put("visitId", visitId);
        return payload;
    }

    private String attentionId(Scenario scenario, String visitId) {
        return createdId(call("POST", "/attentions", attention(scenario, visitId), scenario.vet));
    }

    private String control(Scenario scenario, String attentionId) {
        return createdId(call("POST", "/visits/follow-up", Map.of("attentionId", attentionId,
                "scheduledAt", Instant.now().plusSeconds(172800).toString()), scenario.vet));
    }

    private void revoke(Scenario scenario) {
        assertThat(call("DELETE", "/vet-links/" + scenario.linkId, null, scenario.farmer)
                .status()).isEqualTo(200);
    }

    private long attentionCount(String visitId) {
        return jdbc.queryForObject("SELECT count(*) FROM care_records WHERE appointment_id=?",
                Long.class, UUID.fromString(visitId));
    }

    private long animalAttentionCount(Scenario scenario) {
        return jdbc.queryForObject("SELECT count(*) FROM care_records WHERE animal_id=?",
                Long.class, UUID.fromString(scenario.animalId));
    }

    private String visitStatus(String visitId) {
        return jdbc.queryForObject("SELECT status FROM care_appointments WHERE id=?",
                String.class, UUID.fromString(visitId));
    }

    private void assertCannotCompleteWithoutAttention(Scenario scenario, String visitId) {
        assertThat(attentionCount(visitId)).isZero();
        var response = call("PATCH", "/visits/" + visitId + "/status", Map.of("status", "COMPLETADA"), scenario.vet);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(response.status()).as("completion without clinical record must be rejected")
                    .isEqualTo(409);
            soft.assertThat(response.body().path("errorCode").asText()).isEqualTo("ATTENTION_REQUIRED");
            soft.assertThat(visitStatus(visitId)).as("visit state must remain unchanged").isEqualTo("PROGRAMADA");
            soft.assertThat(attentionCount(visitId)).isZero();
        });
    }

    @Test
    void visitCannotBeCompletedWithoutClinicalAttention_US09() {
        var scenario = scenario();
        assertCannotCompleteWithoutAttention(scenario, visit(scenario));
    }

    @Test
    void followUpCannotBeCompletedWithoutNewClinicalAttention_US09() {
        var scenario = scenario();
        String original = attentionId(scenario, null);
        assertCannotCompleteWithoutAttention(scenario, control(scenario, original));
    }

    @Test
    void revokedVeterinarianCannotReadVisitsOrControlsInAgenda_US18() {
        var scenario = scenario();
        String visit = visit(scenario);
        String control = control(scenario, attentionId(scenario, null));
        revoke(scenario);
        var response = call("GET", "/visits", null, scenario.vet);
        // A collection may legitimately return 200 with revoked resources filtered out.
        assertThat(response.status()).isEqualTo(200);
        var ids = StreamSupport.stream(response.data().spliterator(), false)
                .map(node -> node.path("id").asText()).toList();
        assertThat(ids).as("agenda must not disclose revoked owner's visits or controls")
                .doesNotContain(visit, control);
        assertThat(visitStatus(visit)).isEqualTo("PROGRAMADA");
        assertThat(visitStatus(control)).isEqualTo("PROGRAMADA");
    }

    @Test
    void revokedVeterinarianCannotCancelAssignedVisit_US18() {
        var scenario = scenario();
        String visit = visit(scenario);
        revoke(scenario);
        var response = call("PATCH", "/visits/" + visit + "/status", Map.of("status", "CANCELADA"), scenario.vet);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(response.status()).as("revoked modification").isEqualTo(403);
            soft.assertThat(visitStatus(visit)).isEqualTo("PROGRAMADA");
        });
    }

    @Test
    void revokedVeterinarianCannotCompleteAssignedControl_US18() {
        var scenario = scenario();
        String control = control(scenario, attentionId(scenario, null));
        revoke(scenario);
        var response = call("PATCH", "/visits/" + control + "/status", Map.of("status", "COMPLETADA"), scenario.vet);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(response.status()).as("revoked completion").isEqualTo(403);
            soft.assertThat(visitStatus(control)).isEqualTo("PROGRAMADA");
        });
    }

    private void rejectIncompleteAttention(String field, boolean blank) {
        var scenario = scenario();
        var payload = attention(scenario, null);
        if (blank) payload.put(field, "   "); else payload.remove(field);
        var response = call("POST", "/attentions", payload, scenario.vet);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(response.status()).as("incomplete clinical attention must be rejected").isEqualTo(400);
            soft.assertThat(response.body().path("errorCode").asText()).isEqualTo("VALIDATION_ERROR");
            soft.assertThat(animalAttentionCount(scenario)).as("no incomplete clinical record persisted").isZero();
        });
        LocalDate date = payload.containsKey("attentionDate")
                ? LocalDate.parse((String) payload.get("attentionDate")) : null;
        assertThatThrownBy(() -> CareRecord.register(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                null, "Evaluation", (String) payload.get("description"), date, Instant.now()))
                .isInstanceOfSatisfying(DomainException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("VALIDATION_ERROR"));
    }

    @Test
    void attentionRequiresExplicitDate_US09() { rejectIncompleteAttention("attentionDate", false); }

    @Test
    void attentionRequiresDescription_US09() { rejectIncompleteAttention("description", false); }

    @Test
    void attentionRejectsBlankDescription_US09() { rejectIncompleteAttention("description", true); }

    @Test
    void revokedLinkAlreadyBlocksNewWritesAndClinicalReadsButPreservesHistory_US07_US12_US13_US18() {
        var scenario = scenario();
        String attention = attentionId(scenario, null);
        revoke(scenario);
        assertThat(call("POST", "/visits/schedule", Map.of("animalId", scenario.animalId,
                "scheduledAt", Instant.now().plusSeconds(86400).toString()), scenario.vet).status()).isEqualTo(403);
        assertThat(call("POST", "/visits/follow-up", Map.of("attentionId", attention,
                "scheduledAt", Instant.now().plusSeconds(86400).toString()), scenario.vet).status()).isEqualTo(403);
        assertThat(call("POST", "/attentions", attention(scenario, null), scenario.vet).status()).isEqualTo(403);
        assertThat(call("GET", "/attentions/" + attention, null, scenario.vet).status()).isEqualTo(403);
        assertThat(call("GET", "/animals/" + scenario.animalId + "/medical-history", null, scenario.vet)
                .status()).isEqualTo(403);
        var history = call("GET", "/animals/" + scenario.animalId + "/medical-history", null, scenario.farmer);
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.data()).hasSize(1);
        assertThat(history.data().get(0).path("id").asText()).isEqualTo(attention);
    }

    @Test
    void anotherLinkedVeterinarianCannotManageAssignedVisitOrSeeItInOwnAgenda_US08() {
        var scenario = scenario();
        String visit = visit(scenario);
        User other = user("VETERINARIO");
        link(scenario.farmer, other);
        assertThat(call("PATCH", "/visits/" + visit + "/status", Map.of("status", "CANCELADA"), other)
                .status()).isEqualTo(403);
        assertThat(call("POST", "/attentions", attention(scenario, visit), other).status()).isEqualTo(403);
        var agenda = call("GET", "/visits", null, other);
        assertThat(agenda.status()).isEqualTo(200);
        assertThat(agenda.data()).isEmpty();
        assertThat(visitStatus(visit)).isEqualTo("PROGRAMADA");
        assertThat(attentionCount(visit)).isZero();
    }

    @Test
    void agendaOrdersVisitAndControlAndControlAttentionPreservesOriginal_US08_US09_US12() {
        var scenario = scenario();
        String visit = visit(scenario);
        String original = attentionId(scenario, visit);
        String control = control(scenario, original);
        var agenda = call("GET", "/visits", null, scenario.vet);
        assertThat(agenda.status()).isEqualTo(200);
        assertThat(agenda.data()).hasSize(2);
        assertThat(agenda.data().get(0).path("id").asText()).isEqualTo(visit);
        assertThat(agenda.data().get(1).path("id").asText()).isEqualTo(control);
        assertThat(agenda.data().get(1).path("type").asText()).isEqualTo("CONTROL");
        String followUpAttention = attentionId(scenario, control);
        assertThat(call("POST", "/attentions", attention(scenario, control), scenario.vet).status()).isEqualTo(409);
        assertThat(followUpAttention).isNotEqualTo(original);
        assertThat(visitStatus(control)).isEqualTo("COMPLETADA");
        assertThat(jdbc.queryForObject("SELECT origin_attention_id FROM care_appointments WHERE id=?",
                UUID.class, UUID.fromString(control))).isEqualTo(UUID.fromString(original));
        assertThat(attentionCount(visit)).isEqualTo(1);
        assertThat(attentionCount(control)).isEqualTo(1);
        // Repeating a legitimate completion remains idempotent, but authorization is always rechecked.
        assertThat(call("PATCH", "/visits/" + control + "/status", Map.of("status", "COMPLETADA"), scenario.vet)
                .status()).isEqualTo(200);
        var history = call("GET", "/animals/" + scenario.animalId + "/medical-history", null, scenario.farmer);
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.data()).hasSize(2);
        revoke(scenario);
        assertThat(call("PATCH", "/visits/" + control + "/status", Map.of("status", "COMPLETADA"), scenario.vet)
                .status()).isEqualTo(403);
        assertThat(attentionCount(control)).isEqualTo(1);
    }

    @Test
    void pastSchedulingAndFutureClinicalDatesAreRejected_US07_US09_US12() {
        var scenario = scenario();
        String attention = attentionId(scenario, null);
        assertThat(call("POST", "/visits/schedule", Map.of("animalId", scenario.animalId,
                "scheduledAt", Instant.now().minusSeconds(60).toString()), scenario.vet).status()).isEqualTo(400);
        assertThat(call("POST", "/visits/follow-up", Map.of("attentionId", attention,
                "scheduledAt", Instant.now().minusSeconds(60).toString()), scenario.vet).status()).isEqualTo(400);
        var future = attention(scenario, null);
        future.put("attentionDate", LocalDate.now(ZoneOffset.UTC).plusDays(2).toString());
        assertThat(call("POST", "/attentions", future, scenario.vet).status()).isEqualTo(400);
        assertThatThrownBy(() -> CareRecord.register(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                null, "Evaluation", "Clinical description", LocalDate.now(ZoneOffset.UTC).plusDays(2), Instant.now()))
                .isInstanceOfSatisfying(DomainException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("INVALID_DATE"));
        assertThat(animalAttentionCount(scenario)).isEqualTo(1);
    }

    @Test
    void cancelledVisitRejectsAttentionAndRollsBackClinicalInsert() {
        var scenario = scenario();
        String visit = visit(scenario);
        assertThat(call("PATCH", "/visits/" + visit + "/status", Map.of("status", "CANCELADA"), scenario.vet)
                .status()).isEqualTo(200);
        assertThat(call("POST", "/attentions", attention(scenario, visit), scenario.vet).status()).isEqualTo(409);
        assertThat(attentionCount(visit)).isZero();
        assertThat(visitStatus(visit)).isEqualTo("CANCELADA");
    }

    @Test
    void secondAttentionForSameVisitIsRejectedWithoutChangingHistory() {
        var scenario = scenario();
        String visit = visit(scenario);
        String first = attentionId(scenario, visit);
        var second = call("POST", "/attentions", attention(scenario, visit), scenario.vet);
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.body().path("errorCode").asText()).isEqualTo("ATTENTION_ALREADY_EXISTS");
        assertThat(attentionCount(visit)).isEqualTo(1);
        assertThat(call("GET", "/attentions/" + first, null, scenario.farmer).status()).isEqualTo(200);
        assertThat(visitStatus(visit)).isEqualTo("COMPLETADA");
    }

    private List<Response> simultaneously(IntFunction<Response> action) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var calls = java.util.stream.IntStream.range(0, 2).mapToObj(index -> executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start timeout");
                return action.apply(index);
            })).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(calls.get(0).get(30, TimeUnit.SECONDS), calls.get(1).get(30, TimeUnit.SECONDS));
        }
    }

    private void assertSingleConcurrentAttention(Scenario scenario, String appointment) throws Exception {
        var responses = simultaneously(index -> call("POST", "/attentions", attention(scenario, appointment), scenario.vet));
        assertThat(responses).extracting(Response::status).containsExactlyInAnyOrder(201, 409);
        assertThat(responses.stream().filter(response -> response.status() == 409).findFirst().orElseThrow()
                .body().path("errorCode").asText()).isEqualTo("ATTENTION_ALREADY_EXISTS");
        assertThat(attentionCount(appointment)).isEqualTo(1);
        assertThat(visitStatus(appointment)).isEqualTo("COMPLETADA");
    }

    @Test
    void concurrentVisitAttentionsCreateExactlyOneClinicalRecord() throws Exception {
        var scenario = scenario();
        assertSingleConcurrentAttention(scenario, visit(scenario));
        assertThat(animalAttentionCount(scenario)).isEqualTo(1);
    }

    @Test
    void concurrentControlAttentionsPreserveOriginAndCreateExactlyOneNewRecord() throws Exception {
        var scenario = scenario();
        String original = attentionId(scenario, null);
        assertSingleConcurrentAttention(scenario, control(scenario, original));
        assertThat(animalAttentionCount(scenario)).isEqualTo(2);
        assertThat(call("GET", "/attentions/" + original, null, scenario.farmer).status()).isEqualTo(200);
    }

    @Test
    void multipleIndependentAttentionsRemainAllowed() {
        var scenario = scenario();
        String first = attentionId(scenario, null);
        String second = attentionId(scenario, null);
        assertThat(second).isNotEqualTo(first);
        assertThat(animalAttentionCount(scenario)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM care_records WHERE animal_id=? AND appointment_id IS NULL",
                Long.class, UUID.fromString(scenario.animalId))).isEqualTo(2);
    }

    @Test
    void cancellationAndAttentionAreSerializedWithoutPartialRecords() throws Exception {
        var scenario = scenario();
        String visit = visit(scenario);
        var responses = simultaneously(index -> index == 0
                ? call("POST", "/attentions", attention(scenario, visit), scenario.vet)
                : call("PATCH", "/visits/" + visit + "/status", Map.of("status", "CANCELADA"), scenario.vet));
        if (responses.get(0).status() == 201) {
            assertThat(responses.get(1).status()).isEqualTo(409);
            assertThat(visitStatus(visit)).isEqualTo("COMPLETADA");
            assertThat(attentionCount(visit)).isEqualTo(1);
        } else {
            assertThat(responses.get(0).status()).isEqualTo(409);
            assertThat(responses.get(1).status()).isEqualTo(200);
            assertThat(visitStatus(visit)).isEqualTo("CANCELADA");
            assertThat(attentionCount(visit)).isZero();
        }
    }

    private Response reschedule(String visit, Instant at, User user) {
        return call("PATCH", "/visits/" + visit + "/schedule", Map.of("scheduledAt", at.toString()), user);
    }

    private String expiringVisit(Scenario scenario, Instant expires) {
        return createdId(call("POST", "/visits/schedule", Map.of("animalId", scenario.animalId,
                "scheduledAt", expires.toString(), "reason", "Evaluation"), scenario.vet));
    }

    private void awaitExpiry(Instant expires) throws InterruptedException {
        Thread.sleep(Math.max(1, java.time.Duration.between(Instant.now(), expires).toMillis() + 50));
    }

    @Test
    void reschedulingExpiredVisitKeepsIdentityAndUpdatesBothAgendas() throws Exception {
        var s = scenario();
        Instant expires = Instant.now().plusSeconds(3);
        String visit = expiringVisit(s, expires);
        awaitExpiry(expires);
        assertThat(call("GET", "/visits/upcoming", null, s.farmer).data().isEmpty()).isTrue();
        assertThat(reschedule(visit, expires.minusSeconds(1), s.vet).body().path("errorCode").asText())
                .isEqualTo("INVALID_DATE");
        Instant next = expires.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(3600);
        var result = reschedule(visit, next, s.vet);
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.data().path("id").asText()).isEqualTo(visit);
        assertThat(result.data().path("animalId").asText()).isEqualTo(s.animalId);
        assertThat(result.data().path("reason").asText()).isEqualTo("Evaluation");
        assertThat(result.data().path("status").asText()).isEqualTo("PROGRAMADA");
        for (var agenda : List.of(call("GET", "/visits", null, s.vet),
                call("GET", "/visits/upcoming", null, s.farmer))) {
            assertThat(agenda.status()).isEqualTo(200);
            assertThat(agenda.data().size()).isEqualTo(1);
            assertThat(agenda.data().get(0).path("id").asText()).isEqualTo(visit);
            assertThat(agenda.data().get(0).path("scheduledAt").asText()).isEqualTo(next.toString());
        }
        assertThat(reschedule(visit, next.plusSeconds(3600), s.vet).status()).isEqualTo(409);
    }

    @Test
    void reschedulingRejectsUnauthenticatedWrongRoleForeignVetAndRevokedLink() throws Exception {
        var s = scenario();
        var other = user("VETERINARIO");
        Instant expires = Instant.now().plusSeconds(3);
        String visit = expiringVisit(s, expires);
        awaitExpiry(expires);
        Instant next = expires.plusSeconds(3600);
        assertThat(reschedule(visit, next, null).status()).isEqualTo(401);
        assertThat(reschedule(visit, next, s.farmer).status()).isEqualTo(403);
        assertThat(reschedule(visit, next, other).status()).isEqualTo(403);
        assertThat(reschedule(UUID.randomUUID().toString(), next, s.vet).status()).isEqualTo(404);
        revoke(s);
        assertThat(reschedule(visit, next, s.vet).status()).isEqualTo(403);
        assertThat(visitStatus(visit)).isEqualTo("PROGRAMADA");
    }

    @Test
    void completedAndCancelledCannotBeRescheduledAndOnlyCompletedShowsItsAttention() throws Exception {
        var s = scenario();
        Instant expires = Instant.now().plusSeconds(4);
        String cancelled = expiringVisit(s, expires);
        String completed = expiringVisit(s, expires);
        awaitExpiry(expires);
        assertThat(call("PATCH", "/visits/" + cancelled + "/status", Map.of("status", "CANCELADA"), s.vet)
                .status()).isEqualTo(200);
        String independent = attentionId(s, null);
        String associated = attentionId(s, completed);
        assertThat(reschedule(cancelled, expires.plusSeconds(3600), s.vet).status()).isEqualTo(409);
        var conflict = reschedule(completed, expires.plusSeconds(3600), s.vet);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body().path("errorCode").asText()).isEqualTo("ATTENTION_ALREADY_EXISTS");
        String filter = "/visits?from=" + expires.minusSeconds(1) + "&to=" + expires.plusSeconds(1);
        var agenda = call("GET", filter, null, s.vet);
        assertThat(agenda.data().size()).isEqualTo(2);
        for (JsonNode entry : agenda.data()) {
            assertThat(entry.path("attentionId").isNull()).isEqualTo(entry.path("id").asText().equals(cancelled));
            if (entry.path("id").asText().equals(completed)) {
                assertThat(entry.path("attentionId").asText()).isEqualTo(associated).isNotEqualTo(independent);
            }
        }
        assertThat(call("GET", "/attentions/" + associated, null, s.vet).status()).isEqualTo(200);
        assertThat(call("GET", filter, null, user("VETERINARIO")).data().isEmpty()).isTrue();
        revoke(s);
        assertThat(call("GET", filter, null, s.vet).data().isEmpty()).isTrue();
        assertThat(call("GET", "/attentions/" + associated, null, s.vet).status()).isEqualTo(403);
    }

    @Test
    void rescheduleAndClinicalCompletionSerializeOnTheSameVisit() throws Exception {
        var s = scenario();
        Instant expires = Instant.now().plusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String visit = expiringVisit(s, expires);
        awaitExpiry(expires);
        Instant next = expires.plusSeconds(3600);
        var outcomes = simultaneously(index -> index == 0
                ? call("POST", "/attentions", attention(s, visit), s.vet) : reschedule(visit, next, s.vet));
        assertThat(outcomes.getFirst().status()).isEqualTo(201);
        assertThat(outcomes.getLast().status()).isIn(200, 409);
        assertThat(visitStatus(visit)).isEqualTo("COMPLETADA");
        assertThat(attentionCount(visit)).isEqualTo(1);
        var actual = jdbc.queryForObject("SELECT scheduled_at FROM care_appointments WHERE id=?",
                java.time.OffsetDateTime.class, UUID.fromString(visit));
        assertThat(actual.toInstant()).isEqualTo(outcomes.getLast().status() == 200 ? next : expires);
    }

    @Test
    void databaseUniqueViolationBecomesBusinessConflictAndRollsBackComplements() {
        var scenario = scenario();
        String visit = visit(scenario);
        attentionId(scenario, visit);
        var duplicate = CareRecord.register(UUID.fromString(scenario.animalId),
                accounts.findByEmail(scenario.farmer.email).orElseThrow().getId(),
                accounts.findByEmail(scenario.vet.email).orElseThrow().getId(), UUID.fromString(visit),
                "Duplicate", "Must not persist", LocalDate.now(ZoneOffset.UTC).minusDays(1), Instant.now());
        duplicate.addTreatment("Must roll back", LocalDate.now(ZoneOffset.UTC).minusDays(1));
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> records.save(duplicate)))
                .isInstanceOfSatisfying(DomainException.class,
                        error -> assertThat(error.errorCode()).isEqualTo("ATTENTION_ALREADY_EXISTS"));
        assertThat(attentionCount(visit)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM care_treatments WHERE care_record_id=?",
                Long.class, duplicate.getId())).isZero();
        assertThat(visitStatus(visit)).isEqualTo("COMPLETADA");
    }

    @Test
    void extendedComponentsRoundTripAndLegacyInstructionsKeepTheirContract() {
        var scenario = scenario();
        String date = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
        var payload = attention(scenario, null);
        payload.put("treatments", List.of(
                Map.of("name", "Wound check", "description", "Cleaned the wound", "appliedDate", date),
                Map.of("description", "Legacy treatment", "appliedDate", date)));
        payload.put("vaccinations", List.of(
                Map.of("name", "Vaccine A", "appliedDate", date, "observations", "Observe appetite"),
                Map.of("name", "Vaccine B", "appliedDate", date)));
        payload.put("instructions", "Legacy first version");
        payload.put("careItems", List.of(Map.of("content", "Check water daily"), Map.of("content", "Rest")));
        String id = createdId(call("POST", "/attentions", payload, scenario.vet));
        String path = "/attentions/" + id;
        assertThat(call("POST", path + "/treatments",
                Map.of("name", "Recheck", "description", "Follow-up", "appliedDate", date), scenario.vet).status()).isEqualTo(200);
        assertThat(call("POST", path + "/vaccinations",
                Map.of("name", "Booster", "appliedDate", date, "observations", "Follow-up dose"), scenario.vet).status()).isEqualTo(200);
        var appended = call("POST", path + "/care-items", Map.of("content", "Inspect the wound"), scenario.vet);
        assertThat(appended.status()).isEqualTo(201);
        assertThat(appended.data().path("id").asText()).isNotBlank();
        assertThat(appended.data().path("attentionId").asText()).isEqualTo(id);
        assertThat(appended.data().path("authorId").asText()).isNotBlank();

        var update = call("PUT", path + "/instructions", Map.of("content", "Legacy current"), scenario.vet);
        assertThat(update.status()).isEqualTo(200);
        assertThat(call("GET", path + "/instructions", null, scenario.farmer).data().path("content").asText())
                .isEqualTo("Legacy current");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM care_instruction_versions WHERE care_record_id=?",
                Long.class, UUID.fromString(id))).isEqualTo(2);
        for (User reader : List.of(scenario.farmer, scenario.vet)) {
            var result = call("GET", path, null, reader);
            assertThat(result.status()).isEqualTo(200);
            assertThat(result.data().path("treatments")).hasSize(3).anySatisfy(row -> {
                assertThat(row.path("description").asText()).isEqualTo("Cleaned the wound");
                assertThat(row.path("name").asText()).isEqualTo("Wound check");
                assertThat(row.path("date").asText()).isEqualTo(date);
            }).anySatisfy(row -> {
                assertThat(row.path("description").asText()).isEqualTo("Legacy treatment");
                assertThat(row.path("name").isNull() || row.path("name").isMissingNode()).isTrue();
            });
            assertThat(result.data().path("vaccinations")).hasSize(3).anySatisfy(row ->
                    assertThat(row.path("observations").asText()).isEqualTo("Observe appetite"));
            var cares = call("GET", path + "/care-items", null, reader);
            assertThat(cares.status()).isEqualTo(200);
            assertThat(cares.data()).extracting(row -> row.path("content").asText())
                    .containsExactlyInAnyOrder("Check water daily", "Rest", "Inspect the wound", "Legacy current");
            assertThat(cares.data()).allSatisfy(row -> assertThat(row.path("createdAt").asText()).isNotBlank());
        }
        assertThat(call("POST", path + "/care-items", Map.of("content", "Forbidden"), scenario.farmer).status()).isEqualTo(403);
        var outsider = user("GANADERO");
        assertThat(call("GET", path + "/care-items", null, outsider).status()).isEqualTo(403);
        var anotherVet = user("VETERINARIO");
        link(scenario.farmer, anotherVet);
        assertThat(call("POST", path + "/care-items", Map.of("content", "Forbidden"), anotherVet).status()).isEqualTo(403);
        revoke(scenario);
        assertThat(call("GET", path + "/care-items", null, scenario.vet).status()).isEqualTo(403);
        assertThat(call("POST", path + "/care-items", Map.of("content", "Forbidden"), scenario.vet).status()).isEqualTo(403);
        assertThat(call("GET", path + "/care-items", null, scenario.farmer).data()).hasSize(4);
    }

    @Test
    void generalEditRejectsOtherAccountsAndStaleVersionsAndAuditsPreviousData() throws Exception {
        var scenario = scenario();
        String id = attentionId(scenario, visit(scenario));
        String path = "/attentions/" + id;
        createdId(call("POST", path + "/care-items", Map.of("content", "Preserve this care"), scenario.vet));
        var original = call("GET", path, null, scenario.farmer).data();
        var changes = Map.of("expectedVersion", 0, "title", "Edited title", "description", "Edited description",
                "attentionDate", LocalDate.now(ZoneOffset.UTC).minusDays(2).toString());
        var otherVet = user("VETERINARIO");
        link(scenario.farmer, otherVet);
        assertThat(call("PUT", path, changes, otherVet).status()).isEqualTo(403);
        assertThat(call("PUT", path, changes, scenario.farmer).status()).isEqualTo(403);
        var responses = simultaneously(index -> call("PUT", path, changes, scenario.vet));
        assertThat(responses).extracting(Response::status).containsExactlyInAnyOrder(200, 409);
        assertThat(responses.stream().filter(r -> r.status() == 409).findFirst().orElseThrow()
                .body().path("errorCode").asText()).isEqualTo("ATTENTION_VERSION_CONFLICT");
        var updated = call("GET", path, null, scenario.farmer).data();
        assertThat(updated.path("version").asLong()).isEqualTo(1);
        assertThat(updated.path("title").asText()).isEqualTo("Edited title");
        assertThat(updated.path("animalId")).isEqualTo(original.path("animalId"));
        assertThat(updated.path("veterinarianId")).isEqualTo(original.path("veterinarianId"));
        assertThat(call("GET", path + "/care-items", null, scenario.farmer).data()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT title FROM care_record_edit_history WHERE care_record_id=? AND version=0",
                String.class, UUID.fromString(id))).isEqualTo(original.path("title").asText());
        revoke(scenario);
        assertThat(call("PUT", path, changes, scenario.vet).status()).isEqualTo(403);
    }

    @Test
    void recentCareGroupsByAttentionPaginatesAndNeverIncludesOtherOwners() {
        var scenario = scenario();
        String first = attentionId(scenario, null);
        String second = attentionId(scenario, null);
        attentionId(scenario, null); // No instructions: never listed.
        createdId(call("POST", "/attentions/" + first + "/care-items", Map.of("content", "First care"), scenario.vet));
        assertThat(call("POST", "/attentions/" + second + "/instructions",
                Map.of("content", "Legacy care"), scenario.vet).status()).isEqualTo(201);
        createdId(call("POST", "/attentions/" + first + "/care-items", Map.of("content", "Latest care"), scenario.vet));
        var stranger = scenario();
        var unrelated = attentionId(stranger, null);
        createdId(call("POST", "/attentions/" + unrelated + "/care-items", Map.of("content", "Unrelated"), stranger.vet));
        var page = call("GET", "/attentions/recent-care?size=1", null, scenario.farmer);
        assertThat(page.status()).isEqualTo(200);
        assertThat(page.data().path("hasNext").asBoolean()).isTrue();
        assertThat(page.data().path("content")).hasSize(1);
        assertThat(page.data().at("/content/0/attentionId").asText()).isEqualTo(first);
        assertThat(page.data().at("/content/0/summary").asText()).isEqualTo("Latest care");
        assertThat(page.data().at("/content/0/animalName").asText()).isEqualTo("Clinical test animal");
        var next = call("GET", "/attentions/recent-care?page=1&size=1", null, scenario.farmer);
        assertThat(next.data().at("/content/0/attentionId").asText()).isEqualTo(second);
        assertThat(next.data().path("hasNext").asBoolean()).isFalse();
        assertThat(call("GET", "/attentions/recent-care?size=51", null, scenario.farmer).status()).isEqualTo(400);
        assertThat(call("GET", "/attentions/recent-care", null, scenario.vet).status()).isEqualTo(403);

        assertThat(call("PUT", "/attentions/" + second + "/instructions",
                Map.of("content", "Tied current care"), scenario.vet).status()).isEqualTo(200);
        jdbc.update("""
                UPDATE care_instruction_versions
                SET id = CASE WHEN content = 'Legacy care'
                         THEN '7fffffff-0000-4000-8000-000000000001'::uuid
                         ELSE '80000000-0000-4000-8000-000000000001'::uuid END,
                    created_at = '2020-01-01 00:00:00+00'::timestamptz
                WHERE care_record_id = ?
                """, UUID.fromString(second));
        var legacy = call("GET", "/attentions/" + second + "/instructions", null, scenario.farmer);
        var tiedPage = call("GET", "/attentions/recent-care?page=1&size=1", null, scenario.farmer);
        assertThat(legacy.data().path("content").asText()).isEqualTo("Tied current care");
        assertThat(tiedPage.data().at("/content/0/summary")).isEqualTo(legacy.data().path("content"));
    }

    @Test
    void invalidEmbeddedCareLeavesVisitAndOtherClinicalComponentsUnchanged() {
        var scenario = scenario();
        String visit = visit(scenario);
        var payload = attention(scenario, visit);
        String date = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
        payload.put("treatments", List.of(Map.of("name", "Wound check", "description", "Cleaned", "appliedDate", date)));
        payload.put("vaccinations", List.of(Map.of("name", "Vaccine", "appliedDate", date)));
        payload.put("careItems", List.of(Map.of("content", "Valid care"), Map.of("content", " ")));
        assertThat(call("POST", "/attentions", payload, scenario.vet).status()).isEqualTo(400);
        assertThat(animalAttentionCount(scenario)).isZero();
        assertThat(visitStatus(visit)).isEqualTo("PROGRAMADA");
    }

    @Test
    void transactionRollbackRevertsVisitAttentionAndAllEmbeddedComponents() {
        var scenario = scenario();
        UUID visitId = UUID.fromString(visit(scenario));
        UUID animalId = UUID.fromString(scenario.animalId);
        UUID vetId = accounts.findByEmail(scenario.vet.email).orElseThrow().getId();
        LocalDate date = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        UUID attentionId = new TransactionTemplate(transactions).execute(status -> {
            var saved = careService.registerAttention(vetId, animalId, visitId, "Transactional test",
                    "No record may survive rollback", date,
                    List.of(new CareService.TreatmentInput("Wound check", "Cleaned", date)),
                    List.of(new CareService.VaccinationInput("Vaccine", date, "Observation")),
                    "Legacy care", List.of(new CareService.CareItemInput("Independent care")));
            UUID id = saved.getId();
            for (String table : List.of("care_treatments", "care_vaccinations", "care_instruction_versions", "care_items")) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE care_record_id=?",
                        Long.class, id)).isEqualTo(1);
            }
            status.setRollbackOnly();
            return id;
        });
        assertThat(animalAttentionCount(scenario)).isZero();
        assertThat(visitStatus(visitId.toString())).isEqualTo("PROGRAMADA");
        for (String table : List.of("care_treatments", "care_vaccinations", "care_instruction_versions", "care_items")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE care_record_id=?",
                    Long.class, attentionId)).isZero();
        }
    }
}
