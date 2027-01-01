# Backup to FTP Server

Copies the backups of openHAB to an FTP or FTPS server. SFTP, which is a part of SSH, is not supported.

## Configuration

Enter the settings in `Settings > Add-on Settings > Backup to FTP Server`.

| Setting             | Description                                                                                 |
|---------------------|---------------------------------------------------------------------------------------------|
| `host`              | Name or IP address of the server                                                            |
| `port`              | Port, empty for the default port                                                            |
| `security`          | `EXPLICIT` TLS (default), `IMPLICIT` TLS or `NONE`                                          |
| `verifyCertificate` | Turn this off for a server in the local network that has a self-signed certificate          |
| `username`          | User name                                                                                   |
| `password`          | Password                                                                                    |
| `folder`            | Folder on the server, which is created if necessary (optional)                              |

Some servers, such as vsftpd, only accept files if the TLS session of the login is used again. Turn this off on the server (`require_ssl_reuse=NO` for vsftpd).

The settings can be entered in a file in `conf/services` instead:

```text
org.openhab.backupftp:host=nas.local
org.openhab.backupftp:username=openhab
org.openhab.backupftp:password=secret
org.openhab.backupftp:folder=openHAB
```

## Usage

Choose how often a backup is copied and how many copies are kept in `Settings > Backups > Automatic Backups`. Older automatic copies are deleted. A backup in the list can be copied by hand as well, and is then never deleted.

**Backups contain passwords and access tokens, and are not encrypted.**
