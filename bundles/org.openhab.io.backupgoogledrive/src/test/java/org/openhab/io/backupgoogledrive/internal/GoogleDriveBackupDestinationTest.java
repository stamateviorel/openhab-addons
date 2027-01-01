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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openhab.core.auth.client.oauth2.AccessTokenResponse;
import org.openhab.core.auth.client.oauth2.OAuthClientService;
import org.openhab.core.auth.client.oauth2.OAuthFactory;
import org.openhab.core.auth.client.oauth2.OAuthResponseException;
import org.openhab.core.backup.BackupDestination.Authorization;
import org.openhab.core.backup.BackupDestination.State;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Tests {@link GoogleDriveBackupDestination} with a server that behaves like Google Drive.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class GoogleDriveBackupDestinationTest {

    private static final Map<String, Object> CONFIG = Map.of("clientId", "id", "clientSecret", "secret", "folder",
            "My 'Backups'");
    private static final int SIZE = 2 * ResumableUpload.PART_SIZE + 12345;

    private final HttpClient httpClient = new HttpClient();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final OAuthFactory oAuthFactory = mock(OAuthFactory.class);
    private final OAuthClientService oAuthService = mock(OAuthClientService.class);
    private final AtomicReference<AccessTokenResponse> token = new AtomicReference<>();
    private final List<String> requests = new ArrayList<>();
    private final Deque<String> tokenResponses = new ArrayDeque<>();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private @TempDir @NonNullByDefault({}) Path folder;
    private @NonNullByDefault({}) HttpServer server;
    private @NonNullByDefault({}) String url;
    private @NonNullByDefault({}) GoogleDriveBackupDestination destination;
    /** The number of the part that fails, and how. */
    private int failingPart = -1;
    private int failureStatus;
    private boolean failAfterStoring;
    private int parts;
    private boolean unauthorized;
    private boolean folderExists;
    private boolean fileExists;
    private boolean quotaExceeded;

    @BeforeEach
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.start();
        httpClient.start();
        when(oAuthFactory.createOAuthClientService(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(oAuthService);
        when(oAuthService.getAccessTokenResponse()).thenAnswer(invocation -> token.get());
        doAnswer(invocation -> {
            token.set(invocation.getArgument(0));
            return null;
        }).when(oAuthService).importAccessTokenResponse(any());
        destination = create();
    }

    private GoogleDriveBackupDestination create() {
        GoogleDriveBackupDestination destination = new GoogleDriveBackupDestination(oAuthFactory, httpClient, scheduler,
                Duration.ofMillis(1), url, url + "/device", url + "/token");
        destination.modified(CONFIG);
        return destination;
    }

    @AfterEach
    public void tearDown() throws Exception {
        destination.deactivate();
        scheduler.shutdownNow();
        httpClient.stop();
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        String request = exchange.getRequestMethod() + " " + path
                + (query == null ? "" : "?" + URLDecoder.decode(query, StandardCharsets.UTF_8));
        boolean session = "/session".equals(path);
        if (!session) {
            requests.add(request);
        }
        if ("/device".equals(path) || "/token".equals(path)) {
            requests.add(URLDecoder.decode(new String(body, StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        } else if (!session) {
            assertEquals("Bearer access", exchange.getRequestHeaders().getFirst("Authorization"));
            if (body.length > 0) {
                requests.add(new String(body, StandardCharsets.UTF_8));
            }
        }
        if (unauthorized) {
            respond(exchange, 401, "{\"error\":\"invalid_client\"}");
            return;
        }
        switch (path) {
            case "/device" ->
                respond(exchange, 200, "{\"device_code\":\"device\",\"user_code\":\"ABC-DEF\",\"verification_url\":"
                        + "\"https://example.org/device\",\"expires_in\":900,\"interval\":1}");
            case "/token" -> {
                String response = tokenResponses.remove();
                respond(exchange, response.contains("error") ? 400 : 200, response);
            }
            case "/session" -> handleSession(exchange, body);
            default -> handleApi(exchange, request);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void handleSession(HttpExchange exchange, byte[] body) throws IOException {
        String range = exchange.getRequestHeaders().getFirst("Content-Range");
        if (("bytes */" + SIZE).equals(range)) {
            respondState(exchange, 308);
            return;
        }
        assertNull(exchange.getRequestHeaders().getFirst("Authorization"));
        boolean fails = parts++ == failingPart;
        if (!fails || failAfterStoring) {
            assertEquals("bytes " + received.size() + "-" + (received.size() + body.length - 1) + "/" + SIZE, range);
            received.write(body);
        }
        if (fails) {
            if (failureStatus == 0) {
                exchange.close();
            } else {
                respond(exchange, failureStatus, "");
            }
        } else if (received.size() == SIZE) {
            respond(exchange, 201, "{}");
        } else {
            respondState(exchange, 308);
        }
    }

    private static void setRange(HttpExchange exchange, int size) {
        if (size > 0) {
            exchange.getResponseHeaders().set("Range", "bytes=0-" + (size - 1));
        }
    }

    private void respondState(HttpExchange exchange, int status) throws IOException {
        setRange(exchange, received.size());
        respond(exchange, status, "");
    }

    private void handleApi(HttpExchange exchange, String request) throws IOException {
        if (request.startsWith("GET ")) {
            boolean folder = request.contains("mimeType");
            respond(exchange, 200, "{\"files\":["
                    + (folder ? folderExists ? "{\"id\":\"folder\"}" : "" : fileExists ? "{\"id\":\"old\"}" : "")
                    + "]}");
        } else if (request.startsWith("DELETE ")) {
            respond(exchange, 204, "");
        } else if (request.startsWith("POST /upload")) {
            exchange.getResponseHeaders().set("Location", url + "/session");
            respond(exchange, 200, "");
        } else {
            respond(exchange, quotaExceeded ? 403 : 200,
                    quotaExceeded ? "{\"error\":{\"message\":\"Storage quota exceeded\"}}" : "{\"id\":\"folder\"}");
        }
    }

    private Path createFile() throws IOException {
        byte[] content = new byte[SIZE];
        new Random(1).nextBytes(content);
        return Files.write(folder.resolve("backup 1.zip"), content);
    }

    private void allowAccess() {
        AccessTokenResponse response = new AccessTokenResponse();
        response.setAccessToken("access");
        token.set(response);
    }

    private void waitForState(State state) throws InterruptedException {
        for (int i = 0; i < 500 && destination.getState() != state; i++) {
            Thread.sleep(10);
        }
        assertEquals(state, destination.getState());
    }

    private void assertUploaded(Path file) throws IOException {
        destination.upload(file);
        assertArrayEquals(Files.readAllBytes(file), received.toByteArray());
    }

    @Test
    public void settingsAreRequired() {
        destination.modified(Map.of());

        assertEquals(State.NOT_CONFIGURED, destination.getState());
        assertThrows(IOException.class, () -> destination.authorize());
    }

    @Test
    public void userAllowsTheAccess() throws Exception {
        tokenResponses.add("{\"error\":\"authorization_pending\"}");
        tokenResponses.add("{\"access_token\":\"access\",\"refresh_token\":\"refresh\",\"expires_in\":3599}");
        assertEquals(State.AUTHORIZATION_REQUIRED, destination.getState());

        Authorization authorization = destination.authorize();

        assertEquals("https://example.org/device", authorization.url());
        assertEquals("ABC-DEF", authorization.code());
        waitForState(State.READY);
        assertEquals("refresh", token.get().getRefreshToken());
        assertFalse(token.get().isExpired(Instant.now(), 0));
        assertTrue(requests.getLast().contains("device_code=device"));
        assertTrue(requests.getLast().contains("client_id=id"));
        assertTrue(requests.getLast().contains("client_secret=secret"));
    }

    @Test
    public void refusedAccessIsNotAskedAgain() throws Exception {
        tokenResponses.add("{\"error\":\"access_denied\"}");

        destination.authorize();
        Thread.sleep(2500);

        assertEquals(State.AUTHORIZATION_REQUIRED, destination.getState());
        assertEquals(1, requests.stream().filter("POST /token"::equals).count());
    }

    @Test
    public void storedAccessIsUsedAfterARestart() throws Exception {
        allowAccess();
        destination = create();

        waitForState(State.READY);
    }

    @Test
    public void accessIsKeptIfTheProviderCannotBeReached() throws Exception {
        doThrow(new IOException("offline")).when(oAuthService).getAccessTokenResponse();
        destination = create();

        waitForState(State.READY);
    }

    @Test
    public void revokedAccessIsReported() throws Exception {
        allowAccess();
        destination = create();
        waitForState(State.READY);
        OAuthResponseException revoked = mock(OAuthResponseException.class);
        when(revoked.getError()).thenReturn("invalid_grant");
        doThrow(revoked).when(oAuthService).getAccessTokenResponse();

        assertThrows(IOException.class, () -> destination.upload(createFile()));

        assertEquals(State.AUTHORIZATION_REQUIRED, destination.getState());
    }

    @Test
    public void uploadCreatesTheFolder() throws Exception {
        allowAccess();

        assertUploaded(createFile());

        assertTrue(
                requests.contains("{\"name\":\"My 'Backups'\",\"mimeType\":\"application/vnd.google-apps.folder\"}"));
        assertTrue(requests.contains("{\"name\":\"backup 1.zip\",\"parents\":[\"folder\"]}"));
        assertTrue(requests.stream().anyMatch(request -> request.contains("name = 'My \\'Backups\\''")));
        assertEquals(0, requests.stream().filter(request -> request.startsWith("DELETE")).count());
    }

    @Test
    public void fileWithTheSameNameIsReplacedAfterTheUpload() throws Exception {
        allowAccess();
        folderExists = true;
        fileExists = true;

        assertUploaded(createFile());

        assertEquals("DELETE /drive/v3/files/old", requests.getLast());
    }

    @Test
    public void backupIsDeleted() throws Exception {
        allowAccess();
        folderExists = true;
        fileExists = true;

        destination.delete("backup 1.zip");

        assertEquals("DELETE /drive/v3/files/old", requests.getLast());
    }

    @Test
    public void reasonOfARefusalIsReported() throws Exception {
        allowAccess();
        quotaExceeded = true;

        IOException e = assertThrows(IOException.class, () -> destination.upload(createFile()));

        assertEquals("Google Drive refused the request: Storage quota exceeded", e.getMessage());
    }

    @Test
    public void uploadContinuesAfterAnErrorOfTheServer() throws Exception {
        allowAccess();
        failingPart = 1;
        failureStatus = 503;

        assertUploaded(createFile());

        assertEquals(4, parts);
    }

    @Test
    public void partThatArrivedBeforeTheConnectionWasLostIsNotSentAgain() throws Exception {
        allowAccess();
        failingPart = 0;
        failAfterStoring = true;

        assertUploaded(createFile());

        assertEquals(3, parts);
    }

    @Test
    public void wrongClientIsReported() {
        unauthorized = true;

        IOException e = assertThrows(IOException.class, () -> destination.authorize());

        assertEquals("The provider does not accept the client, check the settings", e.getMessage());
    }

    @Test
    public void accessThatEndsDuringTheUploadIsReported() throws Exception {
        allowAccess();
        failingPart = 1;
        failureStatus = 401;

        IOException e = assertThrows(IOException.class, () -> destination.upload(createFile()));

        assertEquals("The access ended during the upload", e.getMessage());
        assertEquals(2, parts);
    }

    @Test
    public void refusedUploadFails() throws Exception {
        allowAccess();
        failingPart = 1;
        failureStatus = 403;

        assertThrows(IOException.class, () -> destination.upload(createFile()));

        assertEquals(2, parts);
    }
}
