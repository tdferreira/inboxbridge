package dev.inboxbridge.service.oauth;

import java.util.Locale;

/** Keep pending OAuth state and callback redirects aligned with the admin UI catalogs. */
public final class OAuthLanguage {
    private OAuthLanguage() {
    }

    public static String normalize(String language) {
        if (language == null) {
            return "en";
        }
        String[] parts = language.trim().replace('_', '-').toLowerCase(Locale.ROOT).split("-", 3);
        return switch (parts[0]) {
            case "pt" -> parts.length > 1 && parts[1].equals("br") ? "pt-BR" : "pt-PT";
            case "yue" -> "zh";
            case "de", "es", "fr", "ja", "zh", "pl", "uk", "fi", "sv", "it", "el", "nl",
                    "bg", "hr", "cs", "da", "et", "hu", "ga", "lv", "lt", "mt", "ro", "sk", "sl" -> parts[0];
            default -> "en";
        };
    }
}
