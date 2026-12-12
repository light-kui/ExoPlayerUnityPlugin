package com.light.exoplayer.unity;

public interface IUnityMessage
{
    void CreateOESTexture(int playerId, int textureID);
    void OnVideoInfoReady(int playerId, long durationMs, int width, int height);
    void OnPositionUpdate(int playerId, long positionMs);
    void OnSeekCompleted(int playerId, long positionMs);
    void OnPlayWhenReadyChanged(int playerId, boolean playWhenReady, int reason);
    void OnPlaybackStateChanged(int playerId, int playbackState);
}
