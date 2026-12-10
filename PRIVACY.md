# Privacy Policy — Lumen

**Applies to: Lumen v1.0 and later · Last updated: December 2026**

Lumen collects no data. Here is exactly what happens on your device:

## What Lumen does

- Your PDF files are read in place. They are never copied, uploaded, or moved.
- A search index (SQLite database) is stored in the app's private storage on your device.
- No analytics events are recorded.
- No crash reports are sent anywhere.
- The app has no INTERNET permission in its Android Manifest. This means it physically cannot make network requests.

## Permissions used

| Permission | Why |
|---|---|
| `FOREGROUND_SERVICE` | To run indexing in the background with a visible notification |
| `RECEIVE_BOOT_COMPLETED` | To restart background sync after device reboot |
| `WAKE_LOCK` | To keep the processor awake during indexing |
| `POST_NOTIFICATIONS` (Android 13+) | To show the indexing progress notification |

No other permissions are requested or used.

## Data on your device

- **Search index (SQLite):** stored in the app's private storage. Contains extracted text lines from your PDFs. Deleted automatically when you uninstall the app.
- **Folder paths:** the SAF URIs of folders you add to Lumen, stored in app preferences.
- **PDFs from other apps:** if the sending app gives lasting access, or you choose "Keep this PDF searchable", Lumen stores that PDF's text in the search index and permission to read that one file. Both are removed the first time Lumen runs after 7 days without opening it, or when you remove it. The file is never copied. For the last 8 PDFs that other apps let Lumen open only once, Lumen also remembers the name, address and time of opening, until newer ones replace them or you delete the search index.
- **Reading progress:** the last page you viewed per document, stored locally.

## Data sent off your device

Nothing. Ever.

## Third-party SDKs

- **ML Kit Text Recognition (Google):** runs 100% on-device. No data is sent to Google servers.
- No analytics SDKs, no ad SDKs, no crash reporting SDKs.

## Deleting your data

Delete the search index at any time from **Settings → Delete Index**.
Uninstalling the app deletes the index and all app data automatically.

## Contact

If you have questions about this policy, open an issue on the GitHub repository.
