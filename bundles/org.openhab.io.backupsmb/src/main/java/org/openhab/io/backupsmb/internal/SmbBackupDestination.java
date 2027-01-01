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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.backup.BackupDestination;
import org.openhab.core.config.core.ConfigurableService;
import org.openhab.core.config.core.Configuration;
import org.osgi.framework.Constants;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Modified;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.common.SMBRuntimeException;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.hierynomus.smbj.share.Share;

/**
 * Copies backups to a network share.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
@Component(service = BackupDestination.class, configurationPid = SmbBackupDestination.PID, property = Constants.SERVICE_PID
        + "=" + SmbBackupDestination.PID)
@ConfigurableService(category = "io", label = "Backup to Network Share", description_uri = "io:backupsmb")
public class SmbBackupDestination implements BackupDestination {

    static final String PID = "org.openhab.backupsmb";
    private static final String INCOMPLETE_SUFFIX = ".part";
    private static final int TIMEOUT_SECONDS = 60;

    private interface Action {
        void run(DiskShare share, String folder) throws IOException;
    }

    private final Logger logger = LoggerFactory.getLogger(SmbBackupDestination.class);

    private volatile SmbConfiguration config = new SmbConfiguration();

    @Activate
    public SmbBackupDestination(Map<String, Object> config) {
        modified(config);
    }

    @Modified
    void modified(Map<String, Object> config) {
        this.config = new Configuration(config).as(SmbConfiguration.class);
    }

    @Override
    public String getId() {
        return "smb";
    }

    @Override
    public String getLabel() {
        return "Network Share";
    }

    @Override
    public String getConfigurationPID() {
        return PID;
    }

    @Override
    public State getState() {
        return config.host.isBlank() || config.share.isBlank() ? State.NOT_CONFIGURED : State.READY;
    }

    @Override
    public void upload(Path file) throws IOException {
        run((share, folder) -> {
            createFolder(share, folder);
            String target = folder + file.getFileName();
            String incomplete = target + INCOMPLETE_SUFFIX;
            try (File remote = open(share, incomplete)) {
                try (InputStream in = Files.newInputStream(file); OutputStream out = remote.getOutputStream()) {
                    in.transferTo(out);
                }
                remote.rename(target, true);
            } catch (IOException | RuntimeException e) {
                deleteIncomplete(share, incomplete);
                throw e;
            }
        });
    }

    @Override
    public void delete(String name) throws IOException {
        run((share, folder) -> {
            if (share.fileExists(folder + name)) {
                share.rm(folder + name);
            }
        });
    }

    private static File open(DiskShare share, String path) {
        return share.openFile(path, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), Set.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OVERWRITE_IF, null);
    }

    private static void createFolder(DiskShare share, String folder) {
        for (int end = folder.indexOf('\\'); end >= 0; end = folder.indexOf('\\', end + 1)) {
            String path = folder.substring(0, end);
            if (!share.folderExists(path)) {
                share.mkdir(path);
            }
        }
    }

    private void deleteIncomplete(DiskShare share, String path) {
        try {
            if (share.fileExists(path)) {
                share.rm(path);
            }
        } catch (RuntimeException e) {
            logger.debug("Cannot delete the incomplete file '{}': {}", path, e.toString());
        }
    }

    private void run(Action action) throws IOException {
        SmbConfiguration config = this.config;
        SmbConfig smbConfig = SmbConfig.builder().withTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withSoTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build();
        AuthenticationContext authentication = config.username.isBlank() ? AuthenticationContext.guest()
                : new AuthenticationContext(config.username, config.password.toCharArray(), config.domain);
        try (SMBClient client = new SMBClient(smbConfig);
                Connection connection = client.connect(config.host.trim(), config.port);
                Session session = connection.authenticate(authentication);
                Share share = session.connectShare(config.share.trim())) {
            if (!(share instanceof DiskShare diskShare)) {
                throw new IOException("'" + config.share + "' is not a share for files");
            }
            action.run(diskShare, normalizeFolder(config.folder));
        } catch (SMBApiException e) {
            throw new IOException(getMessage(e.getStatus(), config), e);
        } catch (SMBRuntimeException e) {
            throw new IOException("Connection to " + config.host + " failed: " + e.getMessage(), e);
        }
    }

    private static String getMessage(NtStatus status, SmbConfiguration config) {
        return switch (status) {
            case STATUS_LOGON_FAILURE -> "The user name or password is wrong";
            case STATUS_ACCESS_DENIED -> "The user is not allowed to write to the share";
            case STATUS_BAD_NETWORK_NAME -> "The share '" + config.share + "' does not exist";
            case STATUS_DISK_FULL -> "The disk of the server is full";
            default -> "The server refused the request: " + status;
        };
    }

    /**
     * Returns the folder with a backslash at its end, or an empty string for the root of the share.
     */
    static String normalizeFolder(String folder) {
        List<String> names = Stream.of(folder.split("[/\\\\]")).map(String::trim).filter(name -> !name.isEmpty())
                .toList();
        return names.isEmpty() ? "" : String.join("\\", names) + "\\";
    }
}
