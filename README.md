# Kiosk Satellite – Casting Helper 🤷

**Current version: 0.3.8** ([changelog](changelog.md))

- **Y**our kiosk becomes discoverable as a casting destination.
- **O**pen up new possibilities for remote media playback.
- **U**se your existing network to find available devices.
- **T**urn your kiosk into a convenient cast endpoint.
- **U**nlock seamless device discovery across your network.
- **B**ring casting capabilities to your kiosk setup.
- **E**njoy a simpler way to connect and cast.
- ^

<img width="400" height="164" alt="fight club" src="https://github.com/user-attachments/assets/0bcbf7ad-f1e0-46a3-ae24-95fd8cd28101" />


## Installation

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=TRusselo/kiosk-satellite-casting-helper)

Or in Kiosk Satellite open **Settings > Plugin Manager > Add plugin**, paste `https://github.com/TRusselo/kiosk-satellite-casting-helper` and choose **Preview**.

- review it, then **Trust and install**
- turn on its switch
- if the display is not a cast option, reboot the display once

Kiosk Satellite checks for new versions twice a day and shows **New version** on the plugin. Tap update to review and install it.

Installed from a .zip before? Remove Casting Helper first (this clears its settings), then install as above.

## What it does

- The kiosk shows up by name in the cast list. No pairing, no Home Assistant needed.
- Casts play full screen over the dashboard with the player's own controls. The dashboard comes back when casting stops. Tap the screen for a ✕ in the top-left corner, or press back.
- Play, pause, seek, next, previous, the queue and volume work from the phone or computer.
- Closing the app or tab that started the cast doesn't stop it.
- Music already playing on the kiosk pauses when a cast starts. The volume goes back to where it was when the cast ends.
- The cast pauses while the assistant listens and resumes after.
- A paused cast ends on its own after 10 minutes (a setting).
- Maximum video quality per kiosk (a setting, 480p by default). Lower it if video stutters on a slow kiosk.
- Music casts can let the screensaver come on and keep playing (a setting, on by default).

Only apps whose cast button lists TV-style receivers on the network can cast to it.

## License

MIT, see [LICENSE](LICENSE). Credits for the work it builds on are in [NOTICE](NOTICE).

[<img src="https://github.com/user-attachments/assets/2d889b1b-d810-42e5-834c-73a92b9e0966" width="25%">](https://buymeacoffee.com/hfaumogyb)

---

## Development

Needs Python 3, JDK 17 or newer and an Android SDK with platform 35 and build-tools.

```sh
python3 tools/test.py
python3 tools/build.py . --android-platform 35
```

The ZIP is in `dist/`. Install it with **Plugin Manager > Developer Tools > Install from ZIP**.

### Make a release

The source lives on GitLab, which mirrors to GitHub.

1. Add the version's entry at the top of `changelog.md` and set **Current version** above.
2. Commit, tag it (`git tag v0.3.8`) and push the branch and the tag to GitLab.
3. GitHub Actions builds the release that kiosks install and update from. GitLab CI also publishes the ZIP at
   https://gitlab.tiered.top/api/v4/projects/3/packages/generic/casting-helper/latest/casting-helper.zip.

Edit on GitLab only: the mirror overwrites GitHub.
