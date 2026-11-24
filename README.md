# Casting Helper for Kiosk Satellite

A [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) plugin that helps cast video and music to the
kiosk from phones and computers on the same Wi-Fi, using the cast button in supported apps.

- The kiosk shows up by name in the cast list. No pairing, no Home Assistant needed.
- Casts play full screen over the dashboard with the player's own controls, and the dashboard comes back when
  casting stops. Tap the screen for a ✕ in the top-left corner to stop, or press back.
- Play, pause, seek, next, previous, the queue and volume work from the phone or computer as well.
- Music already playing on the kiosk pauses when a cast starts. The volume goes back to where it was when the
  cast ends, unless someone changed it with the buttons meanwhile.
- The cast pauses while the assistant listens and resumes after.
- A paused cast ends on its own after 10 minutes (a setting).
- Music casts can let the screensaver come on and keep playing (a setting, on by default).

Not every app can cast to it: only apps whose cast button lists TV-style receivers on the network.

## Install

The plugin installs from its ZIP:

1. Download the latest release from
   https://gitlab.tiered.top/api/v4/projects/3/packages/generic/casting-helper/latest/casting-helper.zip
   (a particular version is on the project's **Releases** page), or build it (below).
2. In Kiosk Satellite (on the kiosk or its remote admin): **Settings > Plugin Manager > Developer Tools >
   Install from ZIP**, pick the ZIP, then **Trust and install**.
3. Turn the plugin on. To update, install the newer ZIP the same way.

Each kiosk keeps its own IDs, including when Fleet Management copies the plugin's settings to followers.

## Make a release

Push a version tag, for example `git tag v0.3.1 && git push origin v0.3.1`. The pipeline runs the tests, builds
the ZIP, stores it in the project's package registry and creates the release. The tag's version is the
plugin's version. It needs a GitLab runner that can run Docker images.

Before tagging, add the version's entry to `CHANGELOG.md`. After the release, update the public GitHub page
(TRusselo/kiosk-satellite-casting-helper): the version in its README and the same changelog entry.

## Build and test

Needs Python 3, JDK 17 or newer and an Android SDK with platform 35 and build-tools.

```sh
python3 tools/test.py
python3 tools/build.py . --android-platform 35
```

The ZIP is in `dist/`.

## Licence

MIT. See `NOTICE` for the parts that come from other projects.
