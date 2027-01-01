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

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.BytesRequestContent;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpResponseException;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;

import com.google.gson.JsonParser;

/**
 * Sends a file in parts to an upload session, which continues after a lost connection.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
class ResumableUpload {

    /** Has to be a multiple of 320 KiB. */
    static final int PART_SIZE = 10 * 1024 * 1024;
    private static final int TIMEOUT_MINUTES = 10;
    private static final int MAX_FAILURES = 6;

    private final HttpClient httpClient;
    private final Duration retryDelay;

    ResumableUpload(HttpClient httpClient, Duration retryDelay) {
        this.httpClient = httpClient;
        this.retryDelay = retryDelay;
    }

    void send(String sessionUrl, Path file) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(file)) {
            long size = channel.size();
            long position = 0;
            int failures = 0;
            while (true) {
                ContentResponse response = null;
                IOException failure = null;
                try {
                    response = sendPart(sessionUrl, channel, position, size);
                    int status = response.getStatus();
                    if (status == 200 || status == 201) {
                        return;
                    }
                    if (status == 202) {
                        position = getPosition(response);
                        failures = 0;
                        continue;
                    }
                    failure = new IOException("The provider refused a part of the file with status " + status);
                    if (status < 500 && status != 408 && status != 416 && status != 429) {
                        throw new UploadRefusedException(failure.getMessage());
                    }
                } catch (UploadRefusedException e) {
                    throw e;
                } catch (IOException e) {
                    failure = e;
                }
                if (++failures > MAX_FAILURES) {
                    throw failure;
                }
                sleep(retryDelay.multipliedBy(1L << (failures - 1)));
                try {
                    ContentResponse state = requestState(sessionUrl, size);
                    if (state.getStatus() == 404) {
                        throw new UploadRefusedException("The upload has expired");
                    }
                    if (state.getStatus() == 200) {
                        position = getPosition(state);
                    }
                } catch (UploadRefusedException e) {
                    throw e;
                } catch (IOException e) {
                    // The same part is sent again.
                }
            }
        }
    }

    private static class UploadRefusedException extends IOException {
        private static final long serialVersionUID = 1L;

        UploadRefusedException(@Nullable String message) {
            super(message);
        }
    }

    private ContentResponse sendPart(String sessionUrl, SeekableByteChannel channel, long position, long size)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(PART_SIZE, size - position));
        channel.position(position);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                throw new EOFException("The backup was changed while it was copied");
            }
        }
        return send(httpClient.newRequest(sessionUrl).method(HttpMethod.PUT)
                .headers(headers -> headers.put(HttpHeader.CONTENT_RANGE,
                        "bytes " + position + "-" + (position + buffer.capacity() - 1) + "/" + size))
                .body(new BytesRequestContent("application/zip", buffer.array())));
    }

    /** Returns the start of the first range that is missing, for example 100 for "100-199". */
    private static long getPosition(ContentResponse response) throws IOException {
        try {
            String range = JsonParser.parseString(response.getContentAsString()).getAsJsonObject()
                    .getAsJsonArray("nextExpectedRanges").get(0).getAsString();
            return Long.parseLong(range.split("-")[0]);
        } catch (RuntimeException e) {
            throw new IOException("The response of the provider is not valid", e);
        }
    }

    private ContentResponse requestState(String sessionUrl, long size) throws IOException {
        return send(httpClient.newRequest(sessionUrl));
    }

    private static ContentResponse send(Request request) throws IOException {
        try {
            return request.followRedirects(false).timeout(TIMEOUT_MINUTES, TimeUnit.MINUTES).send();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UploadRefusedException("The upload was interrupted");
        } catch (ExecutionException | TimeoutException e) {
            // Jetty reports the status 401 as a failure if the response has no WWW-Authenticate header.
            if (e.getCause() instanceof HttpResponseException) {
                throw new UploadRefusedException("The access ended during the upload");
            }
            throw new IOException("The connection was lost", e);
        }
    }

    private static void sleep(Duration duration) throws IOException {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UploadRefusedException("The upload was interrupted");
        }
    }
}
