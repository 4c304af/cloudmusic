package io.github.proify.lyricon.provider;

import android.media.session.PlaybackState;
import android.os.SharedMemory;

// Keep method declaration order identical to upstream Lyricon AIDL for Binder compatibility.
interface IRemotePlayer {
    void setSong(in byte[] song);
    void setPlaybackState(boolean isPlaying);
    void seekTo(long position);
    void sendText(String text);
    void setPositionUpdateInterval(int interval);
    void setDisplayTranslation(boolean isDisplayTranslation);
    SharedMemory getPositionMemory();
    void setDisplayRoma(boolean isDisplayRoma);
    void setPlaybackState2(in PlaybackState state);
}
