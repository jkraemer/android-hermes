# Hermes for Android

An unofficial Android client for [Hermes Agent](https://github.com/NousResearch/hermes-agent),
not affiliated with Nous Research.

It talks to your own Hermes the way Hermes Desktop does — through the
gateway's WebSocket — so the sessions you start on the phone are the same
sessions the CLI and Desktop see, and the other way round. It looks and feels
like the Claude Android app: open it and start typing.

## What you need

- The Hermes gateway with its Webapp listener on (`webapp.enabled: true`,
  `webapp.host` and `webapp.port` in `config.yaml`).
  `hermes gateway migrate --backends --apply` sets this up.
- A listener address the phone can reach: over Tailscale (plain HTTP is
  allowed) or behind an HTTPS proxy. Set `webapp.public_url` only when a
  reverse proxy or tunnel serves the listener.
- Password login (`dashboard.basic_auth` username, password and secret in
  `config.yaml`, or `HERMES_DASHBOARD_BASIC_AUTH_*`). Hermes keeps the name
  "dashboard" for these settings.
- For replies in a cron run's chat, the job must deliver to the inbox
  (`deliver: inbox`, or combined, like `origin,inbox`).

Tested against Hermes Agent v0.23.6.


## Notifications

Notifications for cron job reports, approvals, questions and finished replies
need the `hermes-app` plugin on your Hermes server and the
[ntfy](https://ntfy.sh) app on the phone. Pushes are end-to-end encrypted. See
[server/README.md](server/README.md) for installing the plugin.

## Install

Releases on this repository carry a signed APK. With
[Obtainium](https://github.com/ImranR98/Obtainium), add this repository's URL
and it installs and updates the app from there.

## Build

```sh
cd android
./gradlew test assembleDebug
```

A release build is shrunk with R8. Signing reads `RELEASE_KEYSTORE`,
`RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`
from the environment; without them `assembleRelease` produces an unsigned APK.
`versionName`/`versionCode` come from `-P` properties (CI passes the release
tag and the commit count); the local default is `dev`/`1`.

End-to-end tests run against a real Hermes in a rootless podman container —
see `e2e/hermes-e2e.sh`.

## License

[GPL-3.0](LICENSE)
