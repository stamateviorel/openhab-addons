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
package org.openhab.io.backuponedrive.internal;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpResponseException;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.StringRequestContent;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.openhab.core.auth.client.oauth2.OAuthFactory;
import org.openhab.core.backup.BackupDestination;
import org.openhab.core.common.ThreadPoolManager;
import org.openhab.core.config.core.ConfigParser;
import org.openhab.core.config.core.ConfigurableService;
import org.openhab.core.io.net.http.HttpClientFactory;
import org.osgi.framework.Constants;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Copies backups to OneDrive.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@Component(service = BackupDestination.class, configurationPid = OneDriveBackupDestination.PID, property = Constants.SERVICE_PID
        + "=" + OneDriveBackupDestination.PID)
@ConfigurableService(category = "io", label = "Backup to OneDrive", description_uri = "io:backuponedrive")
public class OneDriveBackupDestination implements BackupDestination {

    static final String PID = "org.openhab.backuponedrive";
    private static final String API_URL = "https://graph.microsoft.com/v1.0";
    private static final String AUTH_URL = "https://login.microsoftonline.com/common/oauth2/v2.0";
    private static final String DEVICE_URL = AUTH_URL + "/devicecode";
    private static final String TOKEN_URL = AUTH_URL + "/token";
    /** Only gives access to the folder of the app. */
    private static final String SCOPE = "Files.ReadWrite.AppFolder offline_access";
    private static final String APP_FOLDER = "/me/drive/special/approot:/";
    private static final int TIMEOUT_SECONDS = 60;

    private final OAuthFactory oAuthFactory;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;
    private final ResumableUpload resumableUpload;
    private final String apiUrl;
    private final String deviceUrl;
    private final String tokenUrl;

    private @Nullable String handle;
    private volatile @Nullable DeviceAuthorization authorization;

    @Activate
    public OneDriveBackupDestination(@Reference OAuthFactory oAuthFactory,
            @Reference HttpClientFactory httpClientFactory, Map<String, Object> config) {
        this(oAuthFactory, httpClientFactory.getCommonHttpClient(),
                ThreadPoolManager.getScheduledPool(ThreadPoolManager.THREAD_POOL_NAME_COMMON), Duration.ofSeconds(5),
                API_URL, DEVICE_URL, TOKEN_URL);
        modified(config);
    }

    OneDriveBackupDestination(OAuthFactory oAuthFactory, HttpClient httpClient, ScheduledExecutorService scheduler,
            Duration retryDelay, String apiUrl, String deviceUrl, String tokenUrl) {
        this.oAuthFactory = oAuthFactory;
        this.httpClient = httpClient;
        this.scheduler = scheduler;
        this.resumableUpload = new ResumableUpload(httpClient, retryDelay);
        this.apiUrl = apiUrl;
        this.deviceUrl = deviceUrl;
        this.tokenUrl = tokenUrl;
    }

    @Modified
    synchronized void modified(Map<String, Object> config) {
        deactivate();
        String clientId = getText(config, "clientId", "");
        if (clientId.isEmpty()) {
            return;
        }
        // The token is only valid for the client it was created for.
        String handle = PID + ":" + clientId;
        this.handle = handle;
        authorization = new DeviceAuthorization(httpClient, scheduler,
                oAuthFactory.createOAuthClientService(handle, tokenUrl, null, clientId, null, SCOPE, false), deviceUrl,
                tokenUrl, Map.of("client_id", clientId), SCOPE);
    }

    private static String getText(Map<String, Object> config, String name, String defaultValue) {
        String value = ConfigParser.valueAsOrElse(config.get(name), String.class, defaultValue).trim();
        return value.isEmpty() ? defaultValue : value;
    }

    @Deactivate
    synchronized void deactivate() {
        DeviceAuthorization authorization = this.authorization;
        if (authorization != null) {
            authorization.close();
            this.authorization = null;
        }
        String handle = this.handle;
        if (handle != null) {
            oAuthFactory.ungetOAuthService(handle);
            this.handle = null;
        }
    }

    @Override
    public String getId() {
        return "onedrive";
    }

    @Override
    public String getLabel() {
        return "OneDrive";
    }

    @Override
    public String getConfigurationPID() {
        return PID;
    }

    @Override
    public State getState() {
        DeviceAuthorization authorization = this.authorization;
        if (authorization == null) {
            return State.NOT_CONFIGURED;
        }
        return authorization.isAuthorized() ? State.READY : State.AUTHORIZATION_REQUIRED;
    }

    @Override
    public Authorization authorize() throws IOException {
        return getAuthorization().start();
    }

    private DeviceAuthorization getAuthorization() throws IOException {
        DeviceAuthorization authorization = this.authorization;
        if (authorization == null) {
            throw new IOException("The settings are not complete");
        }
        return authorization;
    }

    @Override
    public void upload(Path file) throws IOException {
        JsonObject item = new JsonObject();
        item.addProperty("@microsoft.graph.conflictBehavior", "replace");
        JsonObject content = new JsonObject();
        content.add("item", item);
        ContentResponse session = send(HttpMethod.POST,
                getFileUrl(file.getFileName().toString()) + ":/createUploadSession", content);
        resumableUpload.send(getSessionUrl(getUploadUrl(session)), file);
    }

    @Override
    public void delete(String name) throws IOException {
        send(HttpMethod.DELETE, getFileUrl(name), null);
    }

    private String getFileUrl(String name) {
        return apiUrl + APP_FOLDER + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static @Nullable String getUploadUrl(ContentResponse session) {
        try {
            return JsonParser.parseString(session.getContentAsString()).getAsJsonObject().get("uploadUrl")
                    .getAsString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ContentResponse send(HttpMethod method, String url, @Nullable JsonObject content) throws IOException {
        Request request = httpClient.newRequest(url).method(method).timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        String token = getAuthorization().getAccessToken();
        request.headers(headers -> headers.put(HttpHeader.AUTHORIZATION, "Bearer " + token));
        if (content != null) {
            request.body(new StringRequestContent("application/json", content.toString()));
        }
        ContentResponse response;
        try {
            response = request.send();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            // Jetty reports the status 401 as a failure if the response has no WWW-Authenticate header.
            if (e.getCause() instanceof HttpResponseException) {
                throw new IOException("OneDrive does not accept the access", e);
            }
            throw new IOException("OneDrive cannot be reached", e);
        }
        if (HttpStatus.isSuccess(response.getStatus())
                || (method == HttpMethod.DELETE && response.getStatus() == HttpStatus.NOT_FOUND_404)) {
            return response;
        }
        throw new IOException("OneDrive refused the request: " + getError(response));
    }

    private static String getError(ContentResponse response) {
        try {
            return JsonParser.parseString(response.getContentAsString()).getAsJsonObject().getAsJsonObject("error")
                    .get("message").getAsString();
        } catch (RuntimeException e) {
            return "status " + response.getStatus();
        }
    }

    private static String getSessionUrl(@Nullable String url) throws IOException {
        if (url == null) {
            throw new IOException("OneDrive did not start the upload");
        }
        return url;
    }
}
