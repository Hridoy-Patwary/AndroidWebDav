# DAVShare Companion (Browser Extension)

A lightweight Manifest V3 companion extension for your local **DAVShare** Android server.

## Features
- **Folder Dropdown Upload**: Pick any folder (root + subfolders) from the dropdown, then drag-and-drop or click to upload files straight to your server with a live progress bar.
- **Multi-Word Fuzzy Search**: Search files on your DAVShare server (e.g. `honey bun` matches items with either or both words) with match percentage badges, Copy Link, and Open buttons.
- **Stream & MP4 Detection + Download**: Automatically captures `.m3u8` (prioritizing master playlists) and direct `.mp4` / `.webm` / `.mkv` / `.mov` videos from the active tab (skipping small preview/thumbnail clips), or click **Scan Page** to probe resolutions on the server and download directly into the selected folder.
- **Context Menu**: Right-click any video or link to send it directly to DAVShare.

## Install (Chrome / Edge / Brave / Opera)
1. Open `chrome://extensions` (or `edge://extensions`).
2. Enable **Developer mode**.
3. Click **Load unpacked** and select the `davshare-extension` folder.
4. Click the DAVShare icon, enter your server address (e.g. `http://192.168.1.50:6464`), and click **Connect**.

## Install (Firefox)
1. Open `about:debugging#/runtime/this-firefox`.
2. Click **Load Temporary Add-on…** and select `davshare-extension/manifest.json`.
