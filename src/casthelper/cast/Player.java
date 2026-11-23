// SPDX-License-Identifier: MIT
package casthelper.cast;

/** The video player the controller drives. Calls may come from any thread. */
public interface Player {
    void open();
    /** The whole cast queue as the player's playlist, starting at index. */
    void loadQueue(java.util.List<String> videoIds, int index, double startSeconds);
    /** Play another item of the loaded queue; nothing when it is already the current one. */
    void playAt(int index);
    void play();
    void pause();
    void seek(double seconds);
    void close();
    /** Caption language to show, such as "en"; empty turns captions off. */
    void setCaptions(String languageCode);
}
