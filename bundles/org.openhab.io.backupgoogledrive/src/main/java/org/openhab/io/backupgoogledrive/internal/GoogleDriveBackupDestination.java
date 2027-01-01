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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Copies backups to Google Drive.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@Component(service = BackupDestination.class, configurationPid = GoogleDriveBackupDestination.PID, property = Constants.SERVICE_PID
        + "=" + GoogleDriveBackupDestination.PID)
@ConfigurableService(category = "io", label = "Backup to Google Drive", description_uri = "io:backupgoogledrive")
public class GoogleDriveBackupDestination implements BackupDestination {

    static final String PID = "org.openhab.backupgoogledrive";
    private static final String API_URL = "https://www.googleapis.com";
    private static final String DEVICE_URL = "https://oauth2.googleapis.com/device/code";
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    /** Only gives access to the files that openHAB created. */
    private static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String FILES = "/drive/v3/files";
    private static final String FOLDER_TYPE = "application/vnd.google-apps.folder";
    private static final String DEFAULT_FOLDER = "openHAB Backups";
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
    private volatile String folder = DEFAULT_FOLDER;

    @Activate
    public GoogleDriveBackupDestination(@Reference OAuthFactory oAuthFactory,
            @Reference HttpClientFactory httpClientFactory, Map<String, Object> config) {
        this(oAuthFactory, httpClientFactory.getCommonHttpClient(),
                ThreadPoolManager.getScheduledPool(ThreadPoolManager.THREAD_POOL_NAME_COMMON), Duration.ofSeconds(5),
                API_URL, DEVICE_URL, TOKEN_URL);
        modified(config);
    }

    GoogleDriveBackupDestination(OAuthFactory oAuthFactory, HttpClient httpClient, ScheduledExecutorService scheduler,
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
        String clientSecret = getText(config, "clientSecret", "");
        folder = getText(config, "folder", DEFAULT_FOLDER);
        if (clientId.isEmpty() || clientSecret.isEmpty()) {
            return;
        }
        // The token is only valid for the client it was created for.
        String handle = PID + ":" + clientId;
        this.handle = handle;
        authorization = new DeviceAuthorization(httpClient, scheduler,
                oAuthFactory.createOAuthClientService(handle, tokenUrl, null, clientId, clientSecret, SCOPE, false),
                deviceUrl, tokenUrl, Map.of("client_id", clientId, "client_secret", clientSecret), SCOPE);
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
        return "googledrive";
    }

    @Override
    public String getLabel() {
        return "Google Drive";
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
        String name = file.getFileName().toString();
        String folderId = getFolderId();
        // Google Drive allows several files with the same name.
        List<String> replaced = find(name, folderId);

        JsonObject metadata = new JsonObject();
        metadata.addProperty("name", name);
        JsonArray parents = new JsonArray();
        parents.add(folderId);
        metadata.add("parents", parents);
        ContentResponse session = send(HttpMethod.POST, apiUrl + "/upload/drive/v3/files?uploadType=resumable",
                metadata);
        resumableUpload.send(getSessionUrl(session.getHeaders().get(HttpHeader.LOCATION)), file);

        for (String id : replaced) {
            send(HttpMethod.DELETE, apiUrl + FILES + "/" + id, null);
        }
    }

    @Override
    public void delete(String name) throws IOException {
        for (String id : find(name, getFolderId())) {
            send(HttpMethod.DELETE, apiUrl + FILES + "/" + id, null);
        }
    }

    private String getFolderId() throws IOException {
        String folder = this.folder;
        List<String> ids = find("name = '" + escape(folder) + "' and mimeType = '" + FOLDER_TYPE + "'");
        if (!ids.isEmpty()) {
            return ids.getFirst();
        }
        JsonObject metadata = new JsonObject();
        metadata.addProperty("name", folder);
        metadata.addProperty("mimeType", FOLDER_TYPE);
        return getId(parse(send(HttpMethod.POST, apiUrl + FILES, metadata)));
    }

    private List<String> find(String name, String folderId) throws IOException {
        return find("name = '" + escape(name) + "' and '" + escape(folderId) + "' in parents");
    }

    /**
     * Returns the IDs of the files that match a query. Only files that openHAB created itself are visible to it.
     */
    private List<String> find(String query) throws IOException {
        JsonObject result = parse(send(HttpMethod.GET, apiUrl + FILES + "?fields=files(id)&orderBy=createdTime&q="
                + URLEncoder.encode(query + " and trashed = false", StandardCharsets.UTF_8), null));
        List<String> ids = new ArrayList<>();
        try {
            for (JsonElement file : result.getAsJsonArray("files")) {
                ids.add(getId(file.getAsJsonObject()));
            }
        } catch (RuntimeException e) {
            throw new IOException("The response of Google Drive is not valid", e);
        }
        return ids;
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String getId(JsonObject file) throws IOException {
        JsonElement id = file.get("id");
        if (id == null) {
            throw new IOException("The response of Google Drive is not valid");
        }
        return id.getAsString();
    }

    private static JsonObject parse(ContentResponse response) throws IOException {
        try {
            return JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("The response of Google Drive is not valid", e);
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
                throw new IOException("Google Drive does not accept the access", e);
            }
            throw new IOException("Google Drive cannot be reached", e);
        }
        if (HttpStatus.isSuccess(response.getStatus())
                || (method == HttpMethod.DELETE && response.getStatus() == HttpStatus.NOT_FOUND_404)) {
            return response;
        }
        throw new IOException("Google Drive refused the request: " + getError(response));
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
            throw new IOException("Google Drive did not start the upload");
        }
        return url;
    }
}
