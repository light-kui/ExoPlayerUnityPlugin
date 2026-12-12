package com.light.exoplayer.unity;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.unity3d.player.UnityPlayer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class UnityExoPlayer {
    private static final String TAG = "UnityExoPlayer";

    static {
        try {
            System.loadLibrary("RenderingPlugin");
        } catch (Throwable t) { /* may already be loaded by Unity */ }
    }

    private static native void releaseNativeSurface(int playerId);

    private final static Handler sHandler = new Handler(Looper.getMainLooper());

    static IUnityMessage unityMessage;

    private static final Map<Integer, VideoPlayer> sPlayers = new ConcurrentHashMap<>();

    public static void Init(final String url, IUnityMessage _unityMessage, final int playerId) {
        Log.d(TAG, "Init url=" + url + ", playerId=" + playerId);
        unityMessage = _unityMessage;

        final VideoPlayer existingPlayer = sPlayers.get(playerId);
        if (existingPlayer != null) {
            if (existingPlayer.HasValidSurface()) {
                // 已有有效 Surface：直接无缝切换（不销毁纹理）
                sHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        existingPlayer.SwitchUrl(url);
                    }
                });
            } else {
                // Surface 正在创建中尚未就绪：仅更新待播放 URL，Prepare 时会自动加载最新 URL
                existingPlayer.SetUrl(url);
            }
            return;
        }

        // 仅在首次创建时初始化 native Surface
        releaseNativeSurface(playerId);
        Context context = UnityPlayer.currentActivity != null
                ? UnityPlayer.currentActivity.getApplicationContext()
                : null;

        VideoPlayer vp = new VideoPlayer(context, url, playerId);
        sPlayers.put(playerId, vp);
    }

    public static void CreateSurface(final int playerId, Surface surface, int textureID) {
        final VideoPlayer player = sPlayers.get(playerId);
        if (player == null) {
            return;
        }
        unityMessage.CreateOESTexture(playerId, textureID);
        sHandler.post(new Runnable() {
            @Override
            public void run() {
                player.Prepare(surface);
            }
        });
    }

    public static void Play(int playerId) {
        final VideoPlayer player = sPlayers.get(playerId);
        if (player == null) {
            return;
        }
        sHandler.post(new Runnable() {
            @Override
            public void run() {
                player.Play();
            }
        });
    }

    public static void Pause(int playerId) {
        final VideoPlayer player = sPlayers.get(playerId);
        if (player == null) {
            return;
        }
        sHandler.post(new Runnable() {
            @Override
            public void run() {
                player.Pause();
            }
        });
    }

    public static void Stop(int playerId) {
        final VideoPlayer player = sPlayers.get(playerId);
        if (player == null) {
            return;
        }
        sHandler.post(new Runnable() {
            @Override
            public void run() {
                player.Stop();
                if (sPlayers.get(playerId) == player) {
                    sPlayers.remove(playerId);
                    releaseNativeSurface(playerId);
                }
                System.gc();
            }
        });
    }

    public static void Seek(int playerId, final double percent) {
        final VideoPlayer player = sPlayers.get(playerId);
        if (player == null) {
            return;
        }
        sHandler.post(new Runnable() {
            @Override
            public void run() {
                player.Seek(percent);
            }
        });
    }
}
