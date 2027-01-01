package dev.inboxbridge.service.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.persistence.UserEmailAccount;

/** Bind both encrypted storage and refreshes to the saved account, never its editable label alone. */
public final class SourceGrant {
    private SourceGrant() {}

    public static String subject(UserEmailAccount account) {
        Objects.requireNonNull(account.id, "Unsaved source");
        Objects.requireNonNull(account.userId, "Missing owner");
        return "source-v2:" + account.id + ":" + digest(account.userId, account.id, account.oauthProvider,
                account.protocol, account.host, account.port, account.tls, account.username);
    }

    public static String system(String id) {
        return "system-source-v2:" + digest(id);
    }

    // The full hex digest also makes these keys longer than any legacy user-supplied ID (120).
    public static String digest(Object... fields) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-512");
            for (Object field : fields) {
                byte[] bytes = String.valueOf(field).getBytes(StandardCharsets.UTF_8);
                hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    public static void requireOwner(RuntimeEmailAccount source, UserEmailAccount saved) {
        if (!"USER".equals(source.ownerKind()) || saved == null || saved.userId == null
                || !saved.userId.equals(source.ownerUserId()) || !saved.emailAccountId.equals(source.id())
                || saved.authMethod != InboxBridgeConfig.AuthMethod.OAUTH2 || saved.oauthProvider != source.oauthProvider()
                || saved.protocol != source.protocol() || !saved.host.equals(source.host())
                || saved.port != source.port() || saved.tls != source.tls() || !saved.username.equals(source.username())) {
            throw new IllegalArgumentException("Save the OAuth source before connecting");
        }
    }

    public static void requireEndpoint(InboxBridgeConfig.OAuthProvider provider, InboxBridgeConfig.Protocol protocol,
            String host, int port, boolean tls) {
        if (protocol == null || provider == null) throw new IllegalArgumentException("Missing OAuth provider or protocol");
        boolean imap = protocol == InboxBridgeConfig.Protocol.IMAP;
        boolean allowed = switch (provider) {
            case GOOGLE -> (imap ? "imap.gmail.com" : "pop.gmail.com").equalsIgnoreCase(host)
                    || (imap ? "imap.googlemail.com" : "pop.googlemail.com").equalsIgnoreCase(host);
            case MICROSOFT -> "outlook.office365.com".equalsIgnoreCase(host)
                    || (imap ? "imap-mail.outlook.com" : "pop-mail.outlook.com").equalsIgnoreCase(host);
            default -> false;
        };
        if (!tls || !allowed || port != (imap ? 993 : 995)) {
            throw new IllegalArgumentException("Use the provider's secure IMAP or POP3 endpoint for OAuth");
        }
    }
}
