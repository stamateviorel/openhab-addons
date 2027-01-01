# Backup to Network Share

Copies the backups of openHAB to a network share (SMB 2 or 3), for example on a NAS, a Windows computer or a Samba server.

## Configuration

Enter the settings in `Settings > Add-on Settings > Backup to Network Share`.

| Setting    | Description                                                               |
|------------|---------------------------------------------------------------------------|
| `host`     | Name or IP address of the server                                          |
| `share`    | Name of the share                                                         |
| `folder`   | Folder in the share, which is created if necessary (optional)             |
| `username` | User name, empty for a share that everyone can write to                   |
| `password` | Password                                                                  |
| `domain`   | Only needed for a user of a Windows domain                                |

The settings can be entered in a file in `conf/services` instead:

```text
org.openhab.backupsmb:host=nas.local
org.openhab.backupsmb:share=backup
org.openhab.backupsmb:folder=openHAB
org.openhab.backupsmb:username=openhab
org.openhab.backupsmb:password=secret
```

## Usage

Choose how often a backup is copied and how many copies are kept in `Settings > Backups > Automatic Backups`. Older automatic copies are deleted. A backup in the list can be copied by hand as well, and is then never deleted.

**Backups contain passwords and access tokens, and are not encrypted.**
