# 0.3.9
- the screensaver no longer flashes on during a cast when its idle timeout is 30 seconds or less

# 0.3.8
- fixes casting refused with HTTP 403 ("invalid or missing screen id secret"): screens now get and send the secret the sender service requires, and old screen IDs are replaced automatically (thanks robot00f)
- music app launches marked topic=music go to the music screen
- the cast list shows the kiosk's name even when it is learned late or changed in settings
- new setting: maximum video quality, per kiosk (default 480p). Lower it if video stutters on this kiosk

# 0.3.7
- code cleanup, no change in behaviour

# 0.3.6
- install and update straight from GitHub: Plugin Manager > Add plugin, or the install link in the README

# 0.3.5
- fixes 0.3.4 not installing ("Unexpected or duplicate ZIP entry: NOTICE")

# 0.3.4
- download now includes the license and credits files (did not install, use 0.3.5)

# 0.3.3
- keep player open when sender closes

# 0.3.2
- stays discoverable on kiosks that also run a DLNA renderer
- finds its way back onto the network after Wi-Fi or IP changes
- add broadcast every 30 seconds

# 0.3.0
- first release
