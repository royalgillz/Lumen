# Privacy Policy — Lumen

**Applies to: Lumen v1.0 and later · Last updated: December 2026**

Lumen collects no data. Here is exactly what happens on your device:

## What Lumen does

- Your PDF files are read in place. They are never uploaded or moved, and Lumen only makes a copy of one when you ask it to save it.
- A search index (SQLite database) is stored in the app's private storage on your device.
- No analytics events are recorded.
- No crash reports are sent anywhere.
- The app has no INTERNET permission in its Android Manifest. This means it physically cannot make network requests.

## Permissions used

| Permission | Why |
|---|---|
| `FOREGROUND_SERVICE` | To run indexing in the background with a visible notification |
| `FOREGROUND_SERVICE_DATA_SYNC` (Android 14+) | The kind of background work that is: reading the PDFs you chose |
| `RECEIVE_BOOT_COMPLETED` | To restart background sync after device reboot |
| `WAKE_LOCK` | To keep the processor awake during indexing |
| `POST_NOTIFICATIONS` (Android 13+) | To show the indexing progress notification |

No other permissions are requested or used.

## Data on your device

- **Search index (SQLite):** stored in the app's private storage. Contains extracted text lines from your PDFs. Deleted automatically when you uninstall the app.
- **Folder paths:** the SAF URIs of folders you add to Lumen, stored in app preferences.
- **PDFs from other apps:** when you open a PDF from another app, Lumen stores that PDF's text in the search index and keeps its permission to read that one file, so that you can search and open it again. Your library lists these PDFs under "Other apps". Text and permission are removed the first time Lumen runs after 7 days without opening the PDF, when Android ends the permission, or when you remove the PDF. Lumen copies such a file only when you tap "Save to Lumen-pdfs" or "Save a copy". "Save to Lumen-pdfs" puts the copy into the folder Download/Lumen-pdfs on your phone, where it becomes part of your library and stays until you delete it. "Save a copy" puts it where you choose. Lumen does not store the text of PDFs you open with a password. Where a PDF can be opened only once, Lumen remembers its name, address and time of opening, for the last 8 of them, until you delete the search index.
- **Reading progress:** the last page you viewed per document, stored locally.
- **What you add yourself:** your last 20 searches, your bookmarks and notes, and names you gave documents, stored locally.

## Data sent off your device

Nothing. Ever.

## Third-party SDKs

- **ML Kit Text Recognition (Google):** runs 100% on-device, from a copy inside the app. From version 1.3, Lumen also blocks the usage reports this library makes to Google Play services on your phone (which function ran and how long it took, never the contents of a document).
- No analytics SDKs, no ad SDKs, no crash reporting SDKs.

## Deleting your data

Delete the search index at any time from **Settings → Delete Search Index**. This keeps your folders, bookmarks and notes, document names, reading progress and recent searches.
Uninstalling the app deletes the index and all app data automatically.

## Contact

If you have questions about this policy, open an issue on the GitHub repository.
