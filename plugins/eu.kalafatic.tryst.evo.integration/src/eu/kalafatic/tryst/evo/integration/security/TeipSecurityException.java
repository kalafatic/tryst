package eu.kalafatic.tryst.evo.integration.security;

/**
 * A TEIP-SEC failure with a stable wire code. Codes match the EVO responder so that a
 * TRYST operator sees the exact reason (untrusted peer, revoked identity, replay,
 * downgrade, expired session, …) instead of a generic connectivity error.
 */
public class TeipSecurityException extends Exception {

    private static final long serialVersionUID = 1L;

    public static final String SECURITY_REQUIRED = "SECURITY_REQUIRED";
    public static final String SECURITY_INVALID_HANDSHAKE = "SECURITY_INVALID_HANDSHAKE";
    public static final String SECURITY_UNTRUSTED_PEER = "SECURITY_UNTRUSTED_PEER";
    public static final String SECURITY_UNTRUSTED_SERVER = "SECURITY_UNTRUSTED_SERVER";
    public static final String SECURITY_IDENTITY_REVOKED = "SECURITY_IDENTITY_REVOKED";
    public static final String SECURITY_UNKNOWN_SESSION = "SECURITY_UNKNOWN_SESSION";
    public static final String SECURITY_SESSION_EXPIRED = "SECURITY_SESSION_EXPIRED";
    public static final String SECURITY_REPLAY = "SECURITY_REPLAY";
    public static final String SECURITY_DECRYPTION_FAILED = "SECURITY_DECRYPTION_FAILED";
    public static final String SECURITY_AUTHENTICATION_FAILED = "SECURITY_AUTHENTICATION_FAILED";
    public static final String SECURITY_ENROLLMENT_DENIED = "SECURITY_ENROLLMENT_DENIED";
    public static final String SECURITY_DOWNGRADE_DENIED = "SECURITY_DOWNGRADE_DENIED";
    public static final String SECURITY_IDENTITY_ERROR = "SECURITY_IDENTITY_ERROR";

    private final String code;

    public TeipSecurityException(String code, String message) {
        super(message);
        this.code = code;
    }

    public TeipSecurityException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
