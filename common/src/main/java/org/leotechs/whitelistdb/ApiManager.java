package org.leotechs.whitelistdb;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

public class ApiManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("whitelistdb");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private final HttpClient httpClient;
    private final String apiUrl;
    private final String apiKey;
    private final String apiAuthType;
    private final String placeholderColumn;
    private final String banColumn;
    private final String apiEndpoint;

    public ApiManager(ConfigManager config) {
        ConfigManager.Config cfg = config.get();

        this.apiUrl = normalizeBaseUrl(cfg.getApiUrl());
        this.apiKey = cfg.getApiKey();
        this.apiAuthType = cfg.getApiAuthType();
        this.placeholderColumn = cfg.getPlaceholderColumn();
        this.banColumn = cfg.getBanColumn();
        this.apiEndpoint = cfg.getApiEndpoint();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
    }

    public boolean isPlayerWhitelisted(UUID uuid) {
        HttpResponse<String> response = getPlayerRecord(uuid, "whitelist");
        return response != null && response.statusCode() >= 200 && response.statusCode() < 300;
    }

    public boolean isPlayerBanned(UUID uuid) {
        JsonElement banned = getPlayerField(uuid, "ban", banColumn);
        return banned != null && banned.isJsonPrimitive()
                && banned.getAsJsonPrimitive().isBoolean() && banned.getAsBoolean();
    }

    public String getPlayerPlaceholder(UUID uuid) {
        JsonElement value = getPlayerField(uuid, "placeholder", placeholderColumn);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private JsonElement getPlayerField(UUID uuid, String purpose, String field) {
        HttpResponse<String> response = getPlayerRecord(uuid, purpose);
        if (response == null || response.statusCode() < 200 || response.statusCode() >= 300) {
            return null;
        }

        try {
            JsonObject record = JsonParser.parseString(response.body()).getAsJsonObject();
            if (record.has("data") && record.get("data").isJsonObject()) {
                record = record.getAsJsonObject("data");
            }
            return record.get(field);
        } catch (Exception e) {
            LOGGER.warn("Failed to parse API {} response for {}", purpose, uuid, e);
            return null;
        }
    }

    public boolean banPlayer(UUID uuid, String reason) {
        return updateBanStatus(uuid, true);
    }

    public boolean unbanPlayer(UUID uuid) {
        return updateBanStatus(uuid, false);
    }

    private HttpResponse<String> getPlayerRecord(UUID uuid, String statusName) {
        if (uuid == null) {
            LOGGER.warn("Cannot check {} status for a null UUID", statusName);
            return null;
        }
        if (apiUrl.isBlank() || apiEndpoint == null || apiEndpoint.isBlank()) {
            LOGGER.warn("Cannot check {} status because the API URL or whitelist endpoint is not configured",
                    statusName);
            return null;
        }

        try {
            URI uri = buildUri(apiEndpoint, uuid);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .GET()
                    .header("Accept", "application/json");

            addAuthentication(requestBuilder);

            HttpResponse<String> response = httpClient.send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (response.statusCode() != 404) {
                    LOGGER.warn("API {} check for {} returned HTTP {}",
                            statusName, uuid, response.statusCode());
                }
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("API {} check interrupted for {}", statusName, uuid);
        } catch (Exception e) {
            LOGGER.warn("Failed to check {} status for {}", statusName, uuid, e);
        }
        return null;
    }

    private boolean updateBanStatus(UUID uuid, boolean banned) {
        String action = banned ? "ban" : "unban";
        if (uuid == null) {
            LOGGER.warn("Cannot {} a player with a null UUID", action);
            return false;
        }
        if (apiUrl.isBlank() || apiEndpoint == null || apiEndpoint.isBlank()) {
            LOGGER.warn("Cannot {} player because the API URL or endpoint is not configured", action);
            return false;
        }

        try {
            JsonObject body = new JsonObject();
            body.addProperty(banColumn, banned);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(buildUri(apiEndpoint, uuid))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString()));
            addAuthentication(requestBuilder);

            HttpResponse<String> response = httpClient.send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            LOGGER.warn("API {} request for {} returned HTTP {}", action, uuid, response.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("API {} request interrupted for {}", action, uuid);
        } catch (Exception e) {
            LOGGER.warn("Failed to {} player {} through API", action, uuid, e);
        }
        return false;
    }

    private URI buildUri(String endpoint, UUID uuid) {
        String resolvedEndpoint = endpoint
                .replace("{{uuid}}", uuid.toString())
                .replace("{uuid}", uuid.toString())
                .replace("{UUID}", uuid.toString())
                .replace(":uuid", uuid.toString())
                .replace("%s", uuid.toString());

        String base = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
        String path = resolvedEndpoint.startsWith("/")
                ? resolvedEndpoint
                : "/" + resolvedEndpoint;

        if (!resolvedEndpoint.contains(uuid.toString())
                && !resolvedEndpoint.contains("{uuid}")
                && !resolvedEndpoint.contains("{UUID}")
                && !resolvedEndpoint.contains("{{uuid}}")
                && !resolvedEndpoint.contains(":uuid")
                && !resolvedEndpoint.contains("%s")) {
            if (path.contains("?")) {
                path += (path.contains("=") ? "&" : "?") + "uuid=" + uuid;
            } else {
                path = path.endsWith("/") ? path + uuid : path + "/" + uuid;
            }
        }

        return URI.create(base + path);
    }

    private void addAuthentication(HttpRequest.Builder requestBuilder) {
        if (apiKey == null || apiKey.isBlank()) {
            return;
        }

        String authType = apiAuthType == null ? "" : apiAuthType.trim();
        if (authType.equalsIgnoreCase("none") || authType.isBlank()) {
            return;
        }
        if (authType.equalsIgnoreCase("apikey")
                || authType.equalsIgnoreCase("api-key")
                || authType.equalsIgnoreCase("x-api-key")) {
            requestBuilder.header("X-API-Key", apiKey);
        } else {
            requestBuilder.header("Authorization", authType + " " + apiKey);
        }
    }

    private static String normalizeBaseUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String normalized = url.trim();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            normalized = "https://" + normalized;
        }
        return normalized;
    }
}
