// SPDX-License-Identifier: MIT
package casthelper.cast;

/** What the controller needs from Kiosk Satellite. Implementations may block up to 1 s. */
public interface KsControl {
    void screenOn();
    void stopScreensaver();
    void postponeScreensaver();
    /** Master (media) volume, 0 to 100. */
    int getVolume();
    void setVolume(int percent);
    boolean musicPlaying();
    void pauseMusic();
    boolean cameraViewActive();
}
