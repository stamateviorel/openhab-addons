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

import org.eclipse.jdt.annotation.NonNullByDefault;

/**
 * The settings of a {@link SmbBackupDestination}.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class SmbConfiguration {
    public String host = "";
    public int port = 445;
    public String share = "";
    public String folder = "";
    public String username = "";
    public String password = "";
    public String domain = "";
}
