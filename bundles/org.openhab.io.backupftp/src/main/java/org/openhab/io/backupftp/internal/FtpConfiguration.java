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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * The settings of a {@link FtpBackupDestination}.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class FtpConfiguration {

    public enum Security {
        EXPLICIT,
        IMPLICIT,
        NONE
    }

    public String host = "";
    public @Nullable Integer port;
    public Security security = Security.EXPLICIT;
    public boolean verifyCertificate = true;
    public String username = "";
    public String password = "";
    public String folder = "";
}
