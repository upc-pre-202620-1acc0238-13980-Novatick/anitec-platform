package com.anitec.backend.identity.infrastructure;

import com.anitec.backend.identity.domain.EmailLanguage;
import com.anitec.backend.identity.domain.EmailSender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BrandedEmailTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void verificationPreservesLeadingZerosAndEmbedsTheOriginalImage() throws Exception {
        var body = json.readTree(SecurityEmailTemplates.payload(json, "ANITEC <sender@example.invalid>",
                "farmer@example.invalid", "EMAIL_VERIFICATION", "082731", "es"));
        assertThat(body.path("html").asText()).contains("Verifica tu correo", "082731", "durante 10 minutos",
                "bgcolor=\"#57CF7B\" style=\"padding:22px 12px 27px;color:#FFFFFF;");
        assertThat(body.path("text").asText()).contains("082731", "puedes ignorar", "10 minutos");
        checkImage(body, "verification.jpg");
        writePreview(body, "Preview_Verificacion_OTP.html");
    }

    @Test
    void verificationRendersTheSuppliedDurationInBothRepresentations() {
        var mail = BrandedEmails.verification("000007", true, Duration.ofMinutes(7));
        assertThat(mail.html()).contains("Verify your email", "000007", "7 minutes");
        assertThat(mail.text()).contains("7 minutes");
    }

    @Test
    void invitationUsesTheOriginalImageAndAnInstructionWithoutLinks() throws Exception {
        var mail = BrandedEmails.invitation(new EmailSender.Invitation(EmailLanguage.ES, "Luis Martínez"));
        var body = json.readTree(mail.payload(json, "ANITEC <sender@example.invalid>", "vet@example.invalid"));
        assertThat(mail.html()).contains("Luis Martínez", ">LM</span>", "Ganadero", "Revisa tu invitación en ANITEC",
                        "Abre la aplicación e ingresa a tus solicitudes de vinculación para aceptar o rechazar la invitación",
                        "bgcolor=\"#57CF7B\"", "bgcolor=\"#E8F9EE\"", "background:#57CF7B;color:#FFFFFF;")
                .doesNotContain("href=", "<button", "border-left:");
        assertThat(mail.text()).contains("Luis Martínez", "Revisa tu invitación en ANITEC", "solicitudes de vinculación");
        checkImage(body, "linking.jpg");
        writePreview(body, "Preview_Invitacion_Vinculacion.html");
    }

    @Test
    void invitationEscapesLongUnicodeNamesAndFallsBackWhenNameIsUnavailable() {
        String longName = "Érica <script> \"O’Donnell\" & " + "Z".repeat(120);
        var named = BrandedEmails.invitation(new EmailSender.Invitation(EmailLanguage.EN, longName));
        assertThat(named.html()).contains("Érica &lt;script&gt; &quot;O’Donnell&quot; &amp;", "overflow-wrap:anywhere", ">ÉZ</span>")
                .doesNotContain("<script>");
        assertThat(named.text()).contains(longName);
        var anonymous = BrandedEmails.invitation(new EmailSender.Invitation(EmailLanguage.EN, null));
        assertThat(anonymous.html()).contains("A farmer wants to link", "Review your invitation in ANITEC",
                        "Open the app and go to your linking requests to accept or decline the invitation.")
                .doesNotContain("Linking request</span>");
        assertThat(anonymous.text()).contains("Review your invitation in ANITEC").doesNotContain("null");
    }

    private void checkImage(JsonNode body, String filename) throws Exception {
        assertThat(body.path("attachments").size()).isEqualTo(1);
        var attachment = body.path("attachments").get(0);
        assertThat(attachment.path("filename").asText()).isEqualTo(filename);
        assertThat(attachment.path("content_type").asText()).isEqualTo("image/jpeg");
        assertThat(body.path("html").asText()).contains("src=\"cid:" + attachment.path("content_id").asText() + "\"")
                .doesNotContain("data:image");
        try (var original = getClass().getResourceAsStream("/mail/" + filename)) {
            assertThat(original).isNotNull();
            assertThat(Base64.getDecoder().decode(attachment.path("content").asText()))
                    .isEqualTo(original.readAllBytes());
        }
    }

    private void writePreview(JsonNode body, String filename) throws Exception {
        String output = System.getProperty("anitec.email.preview.directory");
        if (output == null || output.isBlank()) return;
        var attachment = body.path("attachments").get(0);
        String html = body.path("html").asText().replace("cid:" + attachment.path("content_id").asText(),
                "data:image/jpeg;base64," + attachment.path("content").asText());
        var directory = Files.createDirectories(Path.of(output));
        Files.writeString(directory.resolve(filename), html);
    }
}
