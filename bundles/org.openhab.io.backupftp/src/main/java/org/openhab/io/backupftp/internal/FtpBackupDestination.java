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
package org.openhab.io.backupftp.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;
import org.apache.commons.net.util.TrustManagerUtils;
import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.backup.BackupDestination;
import org.openhab.core.config.core.ConfigurableService;
import org.openhab.core.config.core.Configuration;
import org.openhab.io.backupftp.internal.FtpConfiguration.Security;
import org.osgi.framework.Constants;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Modified;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies backups to an FTP or FTPS server.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@Component(service = BackupDestination.class, configurationPid = FtpBackupDestination.PID, property = Constants.SERVICE_PID
        + "=" + FtpBackupDestination.PID)
@ConfigurableService(category = "io", label = "Backup to FTP Server", description_uri = "io:backupftp")
public class FtpBackupDestination implements BackupDestination {

    static final String PID = "org.openhab.backupftp";
    private static final String INCOMPLETE_SUFFIX = ".part";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private interface Action {
        void run(FTPClient client) throws IOException;
    }

    private final Logger logger = LoggerFactory.getLogger(FtpBackupDestination.class);

    private volatile FtpConfiguration config = new FtpConfiguration();

    @Activate
    public FtpBackupDestination(Map<String, Object> config) {
        modified(config);
    }

    @Modified
    void modified(Map<String, Object> config) {
        this.config = new Configuration(config).as(FtpConfiguration.class);
    }

    @Override
    public String getId() {
        return "ftp";
    }

    @Override
    public String getLabel() {
        return "FTP Server";
    }

    @Override
    public String getConfigurationPID() {
        return PID;
    }

    @Override
    public State getState() {
        return config.host.isBlank() || config.username.isBlank() ? State.NOT_CONFIGURED : State.READY;
    }

    @Override
    public void upload(Path file) throws IOException {
        run(client -> {
            String target = file.getFileName().toString();
            String incomplete = target + INCOMPLETE_SUFFIX;
            try (InputStream in = Files.newInputStream(file)) {
                check(client.storeFile(incomplete, in), client);
                // Not all servers replace an existing file.
                client.deleteFile(target);
                check(client.rename(incomplete, target), client);
            } catch (IOException e) {
                deleteIncomplete(client, incomplete);
                throw e;
            }
        });
    }

    @Override
    public void delete(String name) throws IOException {
        run(client -> {
            if (!client.deleteFile(name)) {
                String reply = client.getReplyString();
                String[] names = client.listNames();
                if (names != null && Arrays.asList(names).contains(name)) {
                    throw new IOException("The server refused the request: " + reply.trim());
                }
            }
        });
    }

    private void deleteIncomplete(FTPClient client, String name) {
        try {
            client.deleteFile(name);
        } catch (IOException e) {
            logger.debug("Cannot delete the incomplete file '{}': {}", name, e.toString());
        }
    }

    private void run(Action action) throws IOException {
        FtpConfiguration config = this.config;
        FTPClient client = createClient(config);
        client.setConnectTimeout((int) TIMEOUT.toMillis());
        client.setDefaultTimeout((int) TIMEOUT.toMillis());
        client.setDataTimeout(TIMEOUT);
        // Routers drop the idle control connection during a long transfer.
        client.setControlKeepAliveTimeout(Duration.ofSeconds(30));
        client.setControlEncoding("UTF-8");
        try {
            Integer port = config.port;
            if (port == null) {
                client.connect(config.host.trim());
            } else {
                client.connect(config.host.trim(), port);
            }
            check(FTPReply.isPositiveCompletion(client.getReplyCode()), client);
            if (!client.login(config.username, config.password)) {
                throw new IOException("The user name or password is wrong");
            }
            if (client instanceof FTPSClient secureClient) {
                secureClient.execPBSZ(0);
                secureClient.execPROT("P");
            }
            client.enterLocalPassiveMode();
            check(client.setFileType(FTP.BINARY_FILE_TYPE), client);
            openFolder(client, config.folder);
            action.run(client);
            client.logout();
        } finally {
            if (client.isConnected()) {
                client.disconnect();
            }
        }
    }

    private static FTPClient createClient(FtpConfiguration config) {
        if (config.security == Security.NONE) {
            return new FTPClient();
        }
        FTPSClient client = new FTPSClient(config.security == Security.IMPLICIT);
        if (config.verifyCertificate) {
            // Without a trust manager, the certificate authorities of the Java runtime are used.
            client.setTrustManager(null);
            client.setEndpointCheckingEnabled(true);
        } else {
            client.setTrustManager(TrustManagerUtils.getAcceptAllTrustManager());
        }
        return client;
    }

    private static void openFolder(FTPClient client, String folder) throws IOException {
        if (folder.startsWith("/")) {
            check(client.changeWorkingDirectory("/"), client);
        }
        for (String name : folder.split("/")) {
            if (!name.isBlank() && !client.changeWorkingDirectory(name.trim())) {
                check(client.makeDirectory(name.trim()), client);
                check(client.changeWorkingDirectory(name.trim()), client);
            }
        }
    }

    private static void check(boolean success, FTPClient client) throws IOException {
        if (!success) {
            throw new IOException("The server refused the request: " + client.getReplyString().trim());
        }
    }
}
