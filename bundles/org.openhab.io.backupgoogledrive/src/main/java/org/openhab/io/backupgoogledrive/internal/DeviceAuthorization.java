/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.io.backupgoogledrive.internal;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.FormRequestContent;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpResponseException;
import org.eclipse.jetty.util.Fields;
import org.openhab.core.auth.client.oauth2.AccessTokenResponse;
import org.openhab.core.auth.client.oauth2.OAuthClientService;
import org.openhab.core.auth.client.oauth2.OAuthException;
import org.openhab.core.auth.client.oauth2.OAuthResponseException;
import org.openhab.core.backup.BackupDestination.Authorization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Lets the user allow the access on another device (RFC 8628), because openHAB usually has no address that the provider
 * could redirect to. The device flow of openHAB core is not used, because it does not send the client secret, which
 * Google requires.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
class DeviceAuthorization {

    private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code";
    private static final int TIMEOUT_SECONDS = 20;
    private static final int DEFAULT_INTERVAL_SECONDS = 5;
    private static final int SLOW_DOWN_SECONDS = 5;

    private final Logger logger = LoggerFactory.getLogger(DeviceAuthorization.class);

    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;
    private final OAuthClientService oAuthService;
    private final String deviceUrl;
    private final String tokenUrl;
    private final Map<String, String> client;
    private final String scope;

    private volatile boolean authorized;
    private boolean closed;
    private @Nullable Future<?> poll;

    /**
     * @param client the form fields that identify the client
     */
    DeviceAuthorization(HttpClient httpClient, ScheduledExecutorService scheduler, OAuthClientService oAuthService,
            String deviceUrl, String tokenUrl, Map<String, String> client, String scope) {
        this.httpClient = httpClient;
        this.scheduler = scheduler;
        this.oAuthService = oAuthService;
        this.deviceUrl = deviceUrl;
        this.tokenUrl = tokenUrl;
        this.client = client;
        this.scope = scope;
        scheduler.execute(this::checkStoredToken);
    }

    private void checkStoredToken() {
        try {
            getAccessToken();
        } catch (IOException e) {
            logger.debug("There is no valid token: {}", e.getMessage());
        }
    }

    boolean isAuthorized() {
        return authorized;
    }

    synchronized void close() {
        closed = true;
        cancelPoll();
    }

    private void cancelPoll() {
        Future<?> poll = this.poll;
        if (poll != null) {
            poll.cancel(false);
            this.poll = null;
        }
    }

    String getAccessToken() throws IOException {
        try {
            AccessTokenResponse token = oAuthService.getAccessTokenResponse();
            if (token != null) {
                authorized = true;
                return Objects.requireNonNull(token.getAccessToken());
            }
        } catch (OAuthResponseException e) {
            if (!"invalid_grant".equals(e.getError())) {
                throw new IOException("The access was refused: " + e.getError() + " " + e.getErrorDescription(), e);
            }
            logger.debug("The access has been revoked", e);
        } catch (OAuthException e) {
            throw new IOException("The access was refused: " + e.getMessage(), e);
        } catch (IOException e) {
            // There is a token, but it cannot be refreshed at the moment.
            authorized = true;
            throw e;
        }
        authorized = false;
        throw new IOException("The access is not allowed anymore");
    }

    synchronized Authorization start() throws IOException {
        cancelPoll();
        JsonObject response = post(deviceUrl, Map.of("scope", scope));
        String error = getString(response, "error");
        if (error != null) {
            throw new IOException("The provider refused the request: " + error + " "
                    + requireNonNullElse(getString(response, "error_description"), ""));
        }
        String deviceCode = getString(response, "device_code");
        String userCode = getString(response, "user_code");
        // Google does not use the standardized name.
        String url = requireNonNullElse(getString(response, "verification_uri"),
                requireNonNullElse(getString(response, "verification_url"), ""));
        if (deviceCode == null || userCode == null || !url.startsWith("https://")) {
            throw new IOException("The response of the provider is not valid");
        }
        int interval = getInt(response, "interval", DEFAULT_INTERVAL_SECONDS);
        Instant expires = Instant.now().plusSeconds(getInt(response, "expires_in", 900));
        schedulePoll(deviceCode, interval, expires);
        return new Authorization(url, userCode, expires);
    }

    private synchronized void schedulePoll(String deviceCode, int interval, Instant expires) {
        if (!closed) {
            poll = scheduler.schedule(() -> poll(deviceCode, interval, expires), interval, TimeUnit.SECONDS);
        }
    }

    private void poll(String deviceCode, int interval, Instant expires) {
        if (Instant.now().isAfter(expires)) {
            logger.info("The access was not allowed in time");
            return;
        }
        try {
            JsonObject response = post(tokenUrl, Map.of("device_code", deviceCode, "grant_type", GRANT_TYPE));
            String error = getString(response, "error");
            if (error == null) {
                importToken(response);
            } else if ("authorization_pending".equals(error)) {
                schedulePoll(deviceCode, interval, expires);
            } else if ("slow_down".equals(error)) {
                schedulePoll(deviceCode, interval + SLOW_DOWN_SECONDS, expires);
            } else {
                logger.warn("The access was not allowed: {}", error);
            }
        } catch (IOException e) {
            logger.debug("Cannot check whether the access was allowed", e);
            schedulePoll(deviceCode, interval, expires);
        }
    }

    private synchronized void importToken(JsonObject response) throws IOException {
        String accessToken = getString(response, "access_token");
        String refreshToken = getString(response, "refresh_token");
        if (closed || accessToken == null || refreshToken == null) {
            logger.warn("The provider did not grant permanent access");
            return;
        }
        AccessTokenResponse token = new AccessTokenResponse();
        token.setAccessToken(accessToken);
        token.setRefreshToken(refreshToken);
        token.setTokenType("Bearer");
        token.setExpiresIn(getInt(response, "expires_in", 3600));
        token.setScope(scope);
        token.setCreatedOn(Instant.now());
        try {
            oAuthService.importAccessTokenResponse(token);
        } catch (OAuthException e) {
            throw new IOException(e);
        }
        authorized = true;
    }

    private JsonObject post(String url, Map<String, String> parameters) throws IOException {
        Fields fields = new Fields();
        client.forEach(fields::put);
        parameters.forEach(fields::put);
        try {
            // The reason of a failure is in the body, whatever the status is.
            ContentResponse response = httpClient.POST(url).body(new FormRequestContent(fields))
                    .timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).send();
            return JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            // Jetty reports the status 401 as a failure if the response has no WWW-Authenticate header.
            if (e.getCause() instanceof HttpResponseException) {
                throw new IOException("The provider does not accept the client, check the settings", e);
            }
            throw new IOException("The provider cannot be reached", e);
        } catch (JsonParseException | IllegalStateException e) {
            throw new IOException("The response of the provider is not valid", e);
        }
    }

    private static String requireNonNullElse(@Nullable String value, String defaultValue) {
        return value == null ? defaultValue : value;
    }

    private static @Nullable String getString(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element == null || !element.isJsonPrimitive() ? null : element.getAsString();
    }

    private static int getInt(JsonObject object, String name, int defaultValue) {
        JsonElement element = object.get(name);
        return element == null || !element.isJsonPrimitive() ? defaultValue : element.getAsInt();
    }
}
