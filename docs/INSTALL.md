# Suwayomi Merge installation notes

## Windows MSI

The MSI installs the fork as a separate product; it does not replace an official
Suwayomi Server installation. The Start menu contains **Suwayomi Merge - Start**
and **Suwayomi Merge - Stop** shortcuts. Start is intended to launch the server
without a console window, wait for `http://localhost:4567`, and open that URL
through Windows' default URL handler. Stop targets only the packaged Java PID
recorded by the Start script. Uninstall runs Stop before removing installed
files. The data directory is not an MSI-owned install directory and is retained
on uninstall.

For the default Windows profile, server data and logs are under
`%LOCALAPPDATA%\Suwayomi Merge\data`; logs are in its `logs\` subfolder
(`server.log`, `server-error.log`, and launcher errors in `launcher-error.log`).
The Start script supports `SUWAYOMI_MERGE_DATA` for an explicitly isolated test
directory and leaves the browser's profile-related environment variables alone.

On first creation only, the packaged `server.conf` sets
`initialOpenInBrowserEnabled = false`; the launcher owns opening the single URL.
An existing server configuration is preserved. The package does not change
`kcefEnabled`: the upstream default remains enabled. In an owner-observed test,
the default first start downloaded approximately 589 MB of KCEF files. This is
upstream behavior and remains an explicit owner decision; isolated test profiles
may set `kcefEnabled = false` before their first start to avoid that download.

**Verification status:** the launcher and MSI checks are being added to the
Windows package workflow. Owner-machine Start-menu, default-browser, screenshot,
and uninstall results will be recorded here only after that exact MSI has been
tested; this paragraph is not a claim that those checks have passed.
