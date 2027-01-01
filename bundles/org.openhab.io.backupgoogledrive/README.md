# Backup to Google Drive

Copies the backups of openHAB to Google Drive. openHAB only gets access to the files that it created itself.

## Preparation

Google requires that you create your own access for openHAB, which is free:

1. Create a project in the [Google Cloud console](https://console.cloud.google.com/).
1. Enable the **Google Drive API** for the project.
1. Set up the **Google Auth Platform** (OAuth consent screen) for external users and add the scope `.../auth/drive.file`.
1. Publish the app. While it is in testing, Google ends the access after 7 days.
1. Create an OAuth client of the type **TVs and Limited Input devices**.

## Configuration

Enter the settings in `Settings > Add-on Settings > Backup to Google Drive`.

| Setting        | Description                                                                        |
|----------------|------------------------------------------------------------------------------------|
| `clientId`     | ID of the OAuth client                                                             |
| `clientSecret` | Secret of the OAuth client                                                         |
| `folder`       | Folder in Google Drive, which is created if necessary (default `openHAB Backups`)  |

Then open `Settings > Backups`, select Google Drive and enter the shown code on the page of Google.

The settings can be entered in a file in `conf/services` instead:

```text
org.openhab.backupgoogledrive:clientId=1234.apps.googleusercontent.com
org.openhab.backupgoogledrive:clientSecret=secret
```

## Usage

Choose how often a backup is copied and how many copies are kept in `Settings > Backups > Automatic Backups`. Older automatic copies are deleted. A backup in the list can be copied by hand as well, and is then never deleted.

**Backups contain passwords and access tokens, and are not encrypted.**
