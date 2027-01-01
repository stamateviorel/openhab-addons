# Backup to OneDrive

Copies the backups of openHAB to Microsoft OneDrive. openHAB only gets access to its own folder, `Apps/<name of the app>`.

## Preparation

1. Register an app in the [Microsoft Entra admin center](https://entra.microsoft.com/) for accounts in any organizational directory and personal Microsoft accounts.
1. Allow **public client flows** in the authentication settings of the app.
1. Add the delegated permission `Files.ReadWrite.AppFolder` of Microsoft Graph.

## Configuration

Enter the settings in `Settings > Add-on Settings > Backup to OneDrive`.

| Setting    | Description                           |
|------------|---------------------------------------|
| `clientId` | Application (client) ID of the app    |

Then open `Settings > Backups`, select OneDrive and enter the shown code on the page of Microsoft.

The settings can be entered in a file in `conf/services` instead:

```text
org.openhab.backuponedrive:clientId=00000000-0000-0000-0000-000000000000
```

## Usage

Choose how often a backup is copied and how many copies are kept in `Settings > Backups > Automatic Backups`. Older automatic copies are deleted. A backup in the list can be copied by hand as well, and is then never deleted.

**Backups contain passwords and access tokens, and are not encrypted.**
