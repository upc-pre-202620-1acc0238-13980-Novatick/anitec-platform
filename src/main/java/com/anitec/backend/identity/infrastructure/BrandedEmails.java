package com.anitec.backend.identity.infrastructure;

import com.anitec.backend.identity.domain.EmailSender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.anitec.backend.identity.infrastructure.SecurityEmailTemplates.escape;

final class BrandedEmails {
    private static final Illustration VERIFICATION = new Illustration("verification.jpg");
    private static final Illustration LINKING = new Illustration("linking.jpg");

    private static final String PRIMARY = "#10A363";
    private static final String ACCENT = "#57CF7B";
    private static final String MEDIUM = "#2AC28B";
    private static final String PASTEL = "#E8F9EE";
    private static final String NEUTRAL = "#272727";
    private static final String READABLE_GREEN = "#087747";
    private static final String WHITE = "#FFFFFF";

    private BrandedEmails() {}

    // Resolve the shared palette before interpolating message or account content.
    private static String palette(String template) {
        return template.replace("{primary}", PRIMARY).replace("{accent}", ACCENT)
                .replace("{medium}", MEDIUM).replace("{pastel}", PASTEL)
                .replace("{neutral}", NEUTRAL).replace("{readable-green}", READABLE_GREEN)
                .replace("{white}", WHITE);
    }

    static Message verification(String code, boolean en, Duration ttl) {
        String title = en ? "Verify your email" : "Verifica tu correo";
        String intro = en ? "You’re one step away from using ANITEC. Enter this code in the app to verify your email address."
                : "Estás a un paso de comenzar a utilizar ANITEC. Ingresa este código en la aplicación para verificar tu correo electrónico.";
        long minutes = ttl.toMinutes();
        String validity = en ? "Valid for " + minutes + (minutes == 1 ? " minute" : " minutes") + " from issuance."
                : "Válido durante " + minutes + (minutes == 1 ? " minuto" : " minutos") + " desde su emisión.";
        String ignore = en ? "Ignore this email if you did not request this code."
                : "Si no solicitaste este código, puedes ignorar este mensaje.";
        String text = (en ? "Your ANITEC code to verify your email is: " : "Tu código de ANITEC para verificar tu correo es: ")
                + code + "\n" + validity + "\n" + ignore;
        String details = palette("""
                <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" style="max-width:440px;margin:0 auto;">
                  <tr><td align="center" bgcolor="{pastel}" style="padding:12px 6px;border:1px solid {accent};border-radius:14px;color:{readable-green};font-size:46px;font-weight:800;letter-spacing:0.1em;white-space:nowrap;">%s</td></tr>
                </table>
                <p style="margin:16px 0 0;color:{readable-green};font-weight:bold;">%s</p>
                <p style="margin:18px 0 0;color:{neutral};font-size:14px;">%s</p>
                """).formatted(escape(code), validity, ignore);
        return new Message(en ? "ANITEC - Verify your email" : "ANITEC - Verificar correo", text,
                layout(en, VERIFICATION, 380, en ? "Hands holding a verified envelope" : "Manos sosteniendo un sobre verificado",
                        title, intro, details), VERIFICATION);
    }

    static Message invitation(EmailSender.Invitation invitation) {
        boolean en = invitation.english();
        String name = invitation.senderName();
        String card = name.isBlank() ? "" : palette("""
                <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" bgcolor="{pastel}" style="width:100%%;table-layout:fixed;text-align:left;border:1px solid {accent};border-radius:14px;">
                  <tr>
                    <td width="66" align="center" valign="middle" style="padding:12px 0 12px 8px;">
                      <span style="display:inline-block;border-radius:24px;background:{accent};color:{white};padding:10px;font-weight:bold;">%s</span>
                    </td>
                    <td valign="middle" style="padding:14px 14px 14px 8px;overflow-wrap:anywhere;word-break:break-word;">
                      <strong style="color:{neutral};font-size:17px;">%s</strong><br>
                      <span style="color:{neutral};">%s</span><br>
                      <span style="color:{readable-green};font-size:14px;">%s</span>
                    </td>
                  </tr>
                </table>
                """).formatted(escape(initials(name)), escape(name), en ? "Farmer" : "Ganadero",
                        en ? "Linking request" : "Solicitud de vinculación");
        String instruction = palette("""
                <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" style="margin:20px auto 0;">
                  <tr><td align="center" bgcolor="{pastel}" style="padding:16px 14px;border:1px solid {accent};border-radius:14px;color:{neutral};">
                    <h2 style="margin:0 0 8px;color:{readable-green};font-size:19px;line-height:1.25;font-weight:bold;">%s</h2>
                    <p style="margin:0;">%s</p>
                  </td></tr>
                </table>
                """).formatted(invitation.instructionTitle(), invitation.instruction());
        return new Message(invitation.subject(), invitation.text(),
                layout(en, LINKING, 520, en ? "A farmer and a veterinarian shaking hands" : "Un ganadero y un veterinario se dan la mano",
                        en ? "You have a new invitation!" : "¡Tienes una nueva invitación!", invitation.description(),
                        card + instruction), LINKING);
    }

    private static String layout(boolean en, Illustration image, int width, String alt, String title, String intro, String details) {
        return palette("""
                <!doctype html><html lang="%s"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>%s</title></head>
                <body style="margin:0;padding:0;background:{pastel};color:{neutral};font-family:Poppins,Arial,Helvetica,sans-serif;">
                  <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" bgcolor="{pastel}" style="width:100%%;">
                    <tr><td align="center" style="padding:18px 10px;">
                      <!--[if mso]><table role="presentation" width="600" align="center"><tr><td><![endif]-->
                      <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" bgcolor="#ffffff" style="width:100%%;max-width:600px;background:#fff;border-radius:20px;">
                        <tr><td align="center" bgcolor="{accent}" style="padding:22px 12px 27px;color:{white};border-radius:20px 20px 50%% 50%% / 20px 20px 16%% 16%%;background:{accent};font-size:42px;letter-spacing:0.05em;font-weight:800;">ANITEC</td></tr>
                        <tr><td align="center" style="padding:16px 14px 0;">
                          <img src="cid:%s" width="%d" alt="%s" style="display:block;border:0;width:100%%;max-width:%dpx;height:auto;color:{neutral};font-size:14px;">
                        </td></tr>
                        <tr><td align="center" style="padding:12px 18px 0;font-size:16px;line-height:1.5;">
                          <h1 style="margin:0;color:{primary};font-size:30px;line-height:1.16;font-weight:800;">%s</h1>
                          <p style="margin:14px auto 20px;max-width:490px;">%s</p>
                          %s
                        </td></tr>
                        <tr><td style="padding:22px 18px 19px;">
                          <p style="margin:0;border-top:1px solid {medium};padding-top:15px;color:{readable-green};font-size:14px;text-align:center;"><strong>ANITEC</strong> · <em>%s</em></p>
                        </td></tr>
                        <tr><td bgcolor="{pastel}" style="height:15px;border-radius:35%% 65%% 20px 20px;background:{pastel};background-image:linear-gradient(115deg,{accent},{pastel},{medium});font-size:0;">&nbsp;</td></tr>
                      </table>
                      <!--[if mso]></td></tr></table><![endif]-->
                    </td></tr>
                  </table>
                </body></html>
                """).formatted(en ? "en" : "es", title, image.cid(), width, alt, width, title, intro, details,
                        en ? "We care for what matters" : "Cuidamos lo que importa");
    }

    private static String initials(String name) {
        String[] parts = name.split(" ");
        String first = initial(parts[0]);
        return parts.length == 1 ? first : first + initial(parts[parts.length - 1]);
    }

    private static String initial(String part) {
        return new String(Character.toChars(part.codePointAt(0))).toUpperCase(Locale.ROOT);
    }

    record Message(String subject, String text, String html, Illustration illustration) {
        String payload(ObjectMapper json, String from, String to) {
            var body = new LinkedHashMap<String, Object>();
            body.put("from", from);
            body.put("to", List.of(to));
            body.put("subject", subject);
            body.put("html", html);
            body.put("text", text);
            body.put("attachments", List.of(Map.of(
                    "filename", illustration.filename, "content_type", "image/jpeg",
                    "content_id", illustration.cid(), "content", illustration.base64)));
            try {
                return json.writeValueAsString(body);
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Email serialization unavailable");
            }
        }

        @Override public String toString() { return "BrandedEmail[REDACTED]"; }
    }

    static final class Illustration {
        private final String filename;
        final String base64;

        Illustration(String filename) {
            this.filename = filename;
            try (var input = BrandedEmails.class.getResourceAsStream("/mail/" + filename)) {
                if (input == null) throw new IllegalStateException("Email illustration unavailable");
                base64 = Base64.getEncoder().encodeToString(input.readAllBytes());
            } catch (IOException unavailable) {
                throw new IllegalStateException("Email illustration unavailable");
            }
        }

        String cid() { return "anitec-" + filename; }
    }
}
