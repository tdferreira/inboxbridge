package dev.inboxbridge.web.oauth;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import dev.inboxbridge.service.oauth.OAuthLanguage;
import jakarta.ws.rs.core.UriBuilder;

final class OAuthCallbackRedirectBuilder {

    private OAuthCallbackRedirectBuilder() {
    }

    static URI build(String route, Map<String, String> parameters) {
        UriBuilder builder = UriBuilder.fromPath(route);
        parameters.forEach((key, value) -> {
            if (value != null && !value.isBlank()) {
                builder.queryParam(key, value);
            }
        });
        return builder.build();
    }

    static Map<String, String> parameters(String language, String code, String state, String error, String errorDescription) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("lang", OAuthLanguage.normalize(language));
        parameters.put("code", code);
        parameters.put("state", state);
        parameters.put("error", error);
        parameters.put("error_description", errorDescription);
        return parameters;
    }
}
