package dev.chargeflow.ocpi.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Absolute URLs in responses: from {@code chargeflow.ocpi.base-url}, or else from the current request. */
public class OcpiUrls {

    private final String configuredBase;

    public OcpiUrls(String configuredBase) {
        this.configuredBase = configuredBase == null ? "" : configuredBase;
    }

    /** Scheme, host, port and context path, without a trailing slash. */
    public String base() {
        if (!configuredBase.isEmpty()) {
            return configuredBase;
        }
        return ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    }

    /** The current request with {@code limit} and {@code offset} replaced; every other parameter is kept. */
    public String nextPage(HttpServletRequest request, int offset, int limit) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        StringBuilder url = new StringBuilder(base()).append(path).append('?');
        for (Map.Entry<String, String[]> parameter : request.getParameterMap().entrySet()) {
            String name = parameter.getKey();
            if (name.equals("offset") || name.equals("limit")) {
                continue;
            }
            for (String value : parameter.getValue()) {
                url.append(encode(name)).append('=').append(encode(value)).append('&');
            }
        }
        return url.append("limit=").append(limit).append("&offset=").append(offset).toString();
    }

    private static String encode(String value) {
        // '+' would read as a space on the other side
        return UriUtils.encodeQueryParam(value, StandardCharsets.UTF_8).replace("+", "%2B");
    }
}
