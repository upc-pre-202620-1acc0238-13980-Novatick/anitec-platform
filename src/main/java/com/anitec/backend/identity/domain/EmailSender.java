package com.anitec.backend.identity.domain;

/**
 * Outbound port for direct veterinary invitations and provider readiness. Security
 * code issuance uses SecurityEmailDelivery instead. Production adapter: Resend. Dev/test adapter:
 * unavailable provider (no body logging). A provider acceptance is reported as SENT; any failure as
 * UNCONFIRMED (US14/US25: the record is never rolled back by an e-mail
 * failure, and a sent e-mail never equals a verified account).
 */
public interface EmailSender {

    /**
     * @return true if the provider accepted the message (emailDelivery =
     * "SENT"); false when delivery cannot be confirmed ("UNCONFIRMED").
     */
    boolean send(String to, String subject, String body);

    default boolean sendInvitation(String to, Invitation invitation) {
        return send(to, invitation.subject(), invitation.text());
    }

    record Invitation(EmailLanguage language, String senderName) {
        public Invitation {
            senderName = senderName == null ? "" : senderName.replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        }

        public boolean english() { return language == EmailLanguage.EN; }

        public String subject() {
            return english() ? "ANITEC - Veterinary linking invitation" : "ANITEC - Invitación de vinculación";
        }

        public String description() {
            return english()
                    ? "A farmer wants to link with you to help manage the health and well-being of their animals."
                    : "Un ganadero desea vincularse contigo para gestionar la salud y el bienestar de sus animales.";
        }

        public String instructionTitle() {
            return english() ? "Review your invitation in ANITEC" : "Revisa tu invitación en ANITEC";
        }

        public String instruction() {
            return english() ? "Open the app and go to your linking requests to accept or decline the invitation."
                    : "Abre la aplicación e ingresa a tus solicitudes de vinculación para aceptar o rechazar la invitación";
        }

        public String text() {
            String sender = senderName.isEmpty() ? "" : "\n\n" + senderName + " · " + (english() ? "Farmer" : "Ganadero");
            return (english() ? "Hello," : "Hola,") + "\n\n" + description() + sender + "\n\n"
                    + instructionTitle() + "\n" + instruction();
        }
    }
    /** Readiness is opt-in; console/unconfigured adapters cannot enable password recovery. */
    default boolean passwordRecoveryConfigured() { return false; }

}
