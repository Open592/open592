package org.open592.runtime.applet;

/** Clean-room audio clip contract replacing the removed {@code java.applet.AudioClip} interface. */
public interface CompatAudioClip {

    /** Starts playing this audio clip from the beginning. */
    void play();

    /** Starts playing this audio clip in a continuous loop. */
    void loop();

    /** Stops playing this audio clip. */
    void stop();
}
