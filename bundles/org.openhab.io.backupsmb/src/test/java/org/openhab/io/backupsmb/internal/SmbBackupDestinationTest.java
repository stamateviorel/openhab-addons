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
package org.openhab.io.backupsmb.internal;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Stream;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openhab.core.backup.BackupDestination.State;

/**
 * Tests {@link SmbBackupDestination}.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class SmbBackupDestinationTest {

    private @TempDir @NonNullByDefault({}) Path folder;

    @Test
    public void folderIsNormalized() {
        assertEquals("", SmbBackupDestination.normalizeFolder(" "));
        assertEquals("", SmbBackupDestination.normalizeFolder("/"));
        assertEquals("a b\\c\\", SmbBackupDestination.normalizeFolder("/a b//c/"));
        assertEquals("a\\b\\", SmbBackupDestination.normalizeFolder("\\a\\b"));
    }

    @Test
    public void serverAndShareAreRequired() {
        assertEquals(State.NOT_CONFIGURED, new SmbBackupDestination(Map.of("host", "nas")).getState());
        assertEquals(State.READY, new SmbBackupDestination(Map.of("host", "nas", "share", "backup")).getState());
    }

    /**
     * Needs a server with a share "backup", whose files are in the folder given by the environment variable SMB_FOLDER.
     */
    @Test
    public void filesAreStoredAndDeleted() throws IOException {
        String shared = System.getenv("SMB_FOLDER");
        assumeTrue(shared != null);
        Path target = Path.of(shared, "openHAB", "house 1");
        Map<String, Object> config = new HashMap<>(Map.of("host", "127.0.0.1", "port",
                Integer.valueOf(Objects.requireNonNullElse(System.getenv("SMB_PORT"), "445")), "share", "backup",
                "folder", "openHAB/house 1"));
        for (String name : List.of("username", "password")) {
            String value = System.getenv("SMB_" + name.toUpperCase(Locale.ROOT));
            if (value != null) {
                config.put(name, value);
            }
        }
        SmbBackupDestination destination = new SmbBackupDestination(config);
        byte[] content = new byte[30_000_000];
        new Random(1).nextBytes(content);
        Path file = Files.write(folder.resolve("backup.zip"), content);

        destination.upload(file);
        destination.upload(file);

        assertArrayEquals(content, Files.readAllBytes(target.resolve("backup.zip")));
        try (Stream<Path> files = Files.list(target)) {
            assertEquals(1, files.count());
        }
        destination.delete("backup.zip");
        destination.delete("backup.zip");
        assertFalse(Files.exists(target.resolve("backup.zip")));

        config.put("share", "other");
        destination.modified(config);
        IOException e = assertThrows(IOException.class, () -> destination.upload(file));
        assertEquals("The share 'other' does not exist", e.getMessage());
    }
}
