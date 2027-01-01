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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.ssl.SslConfigurationFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;
import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.openhab.core.backup.BackupDestination.State;
import org.openhab.io.backupftp.internal.FtpConfiguration.Security;

/**
 * Tests {@link FtpBackupDestination}.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class FtpBackupDestinationTest {

    private static final String PASSWORD = "secret";

    private @TempDir @NonNullByDefault({}) Path root;
    private @NonNullByDefault({}) Path home;
    private @NonNullByDefault({}) Path file;
    private final Map<String, Object> config = new HashMap<>();
    private final FtpServerFactory serverFactory = new FtpServerFactory();
    private @NonNullByDefault({}) FtpServer server;

    @BeforeEach
    public void setUp() throws Exception {
        home = Files.createDirectory(root.resolve("home"));
        byte[] content = new byte[5_000_000];
        new Random(1).nextBytes(content);
        file = Files.write(root.resolve("backup.zip"), content);
        setWritable(true);
    }

    private void setWritable(boolean writable) throws Exception {
        BaseUser user = new BaseUser();
        user.setName("openhab");
        user.setPassword(PASSWORD);
        user.setHomeDirectory(home.toString());
        user.setAuthorities(writable ? List.of(new WritePermission()) : List.of());
        serverFactory.getUserManager().save(user);
    }

    private FtpBackupDestination start(Security security) throws Exception {
        ListenerFactory listener = new ListenerFactory();
        listener.setServerAddress("127.0.0.1");
        listener.setPort(0);
        if (security != Security.NONE) {
            Path keyStore = root.resolve("keys.p12");
            Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "ftp", "-keyalg", "RSA", "-dname", "CN=localhost", "-storetype", "PKCS12",
                    "-keystore", keyStore.toString(), "-storepass", PASSWORD).inheritIO().start();
            assertEquals(0, process.waitFor());
            SslConfigurationFactory ssl = new SslConfigurationFactory();
            ssl.setKeystoreFile(keyStore.toFile());
            ssl.setKeystoreType("PKCS12");
            ssl.setKeystorePassword(PASSWORD);
            listener.setSslConfiguration(ssl.createSslConfiguration());
            listener.setImplicitSsl(security == Security.IMPLICIT);
        }
        serverFactory.addListener("default", listener.createListener());
        server = serverFactory.createServer();
        server.start();
        config.putAll(Map.of("host", "127.0.0.1", "port", serverFactory.getListener("default").getPort(), "security",
                security.name(), "verifyCertificate", false, "username", "openhab", "password", PASSWORD, "folder",
                "/openHAB/house 1"));
        return new FtpBackupDestination(config);
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    public void serverAndUserAreRequired() {
        assertEquals(State.NOT_CONFIGURED, new FtpBackupDestination(Map.of("host", "nas")).getState());
        assertEquals(State.READY, new FtpBackupDestination(Map.of("host", "nas", "username", "me")).getState());
    }

    @ParameterizedTest
    @EnumSource
    public void filesAreStoredReplacedAndDeleted(Security security) throws Exception {
        FtpBackupDestination destination = start(security);
        Path folder = home.resolve("openHAB/house 1");

        destination.upload(file);
        destination.upload(file);

        assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(folder.resolve("backup.zip")));
        try (Stream<Path> files = Files.list(folder)) {
            assertEquals(1, files.count());
        }
        destination.delete("backup.zip");
        destination.delete("backup.zip");
        assertFalse(Files.exists(folder.resolve("backup.zip")));
    }

    @Test
    public void unknownCertificateIsRefused() throws Exception {
        FtpBackupDestination destination = start(Security.EXPLICIT);
        config.put("verifyCertificate", true);
        destination.modified(config);

        assertThrows(IOException.class, () -> destination.upload(file));
    }

    @Test
    public void wrongPasswordIsReported() throws Exception {
        FtpBackupDestination destination = start(Security.NONE);
        config.put("password", "wrong");
        destination.modified(config);

        IOException e = assertThrows(IOException.class, () -> destination.upload(file));
        assertEquals("The user name or password is wrong", e.getMessage());
    }

    @Test
    public void missingPermissionIsReported() throws Exception {
        setWritable(false);
        FtpBackupDestination destination = start(Security.NONE);

        IOException e = assertThrows(IOException.class, () -> destination.upload(file));
        assertTrue(String.valueOf(e.getMessage()).startsWith("The server refused the request: 5"), e.getMessage());
    }

    @Test
    public void deletionThatIsNotPermittedIsReported() throws Exception {
        FtpBackupDestination destination = start(Security.NONE);
        destination.upload(file);
        setWritable(false);

        assertThrows(IOException.class, () -> destination.delete("backup.zip"));
    }
}
