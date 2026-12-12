package com.light.exoplayer.unity;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.OnObbStateChangeListener;
import android.os.storage.StorageManager;
import android.util.Log;
import android.view.Surface;


import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@UnstableApi
public class VideoPlayer {
    private final String TAG = "VideoPlayer";

    private static final String DEFAULT_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private static final long POLL_INTERVAL_MS = 1000L;

    private final Context mContext;
    private String mUrl;
    private final int mPlayerId;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private Surface mSurface;
    private ExoPlayer mPlayer;

    private volatile boolean mReadyToPlay;
    private volatile long mDuration;
    private volatile int mVideoWidth;
    private volatile int mVideoHeight;
    private volatile boolean mIsSeeking = false;

    private final Runnable mPositionPoller = new Runnable() {
        @Override
        public void run() {
            if (mPlayer != null) {
                if (!mIsSeeking && mPlayer.isPlaying()) {
                    long pos = Math.max(0, mPlayer.getCurrentPosition());
                    UnityExoPlayer.unityMessage.OnPositionUpdate(mPlayerId, pos);
                }
                mMainHandler.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    public VideoPlayer(Context context, String url, int playerId) {
        mContext = context;
        mUrl = url;
        this.mPlayerId = playerId;
        Log.d(TAG, "VideoPlayer created playerId=" + playerId);
    }

    public void Prepare(Surface surface) {
        mSurface = surface;

        Uri uri = ParseFilePath();
        DataSource.Factory dataSourceFactory = buildDataSourceFactory(mContext, uri);
        MediaSource videoSource = buildMediaSource(uri, dataSourceFactory);
        Log.d(TAG, "Prepare " + mUrl);

        if (mPlayer != null) {
            mMainHandler.removeCallbacks(mPositionPoller);
            mPlayer.release();
        }

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 30000, 1000, 2000)
                .setTargetBufferBytes(128 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();
        mPlayer = new ExoPlayer.Builder(mContext).setLoadControl(loadControl).build();
        mPlayer.setVolume(1f);
        AddPlayerListener();
        mPlayer.setVideoSurface(mSurface);
        mPlayer.setMediaSource(videoSource);
        mPlayer.prepare();

        mPlayer.setRepeatMode(Player.REPEAT_MODE_OFF);
        mPlayer.setPlayWhenReady(true);

        mMainHandler.post(mPositionPoller);
    }

    private void AddPlayerListener() {
        mPlayer.addListener(new Player.Listener() {
            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                UnityExoPlayer.unityMessage.OnPlayWhenReadyChanged(mPlayerId, playWhenReady, reason);
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (!mReadyToPlay && playbackState == Player.STATE_READY) {
                    mReadyToPlay = true;
                    notifyVideoInfoReady();
                }

                // Seek 完成后，播放器会从 STATE_BUFFERING 回到 STATE_READY（或已处于 READY）
                if (mIsSeeking && playbackState == Player.STATE_READY) {
                    mIsSeeking = false;
                    long pos = Math.max(0, mPlayer.getCurrentPosition());
                    UnityExoPlayer.unityMessage.OnSeekCompleted(mPlayerId, pos);
                }

                UnityExoPlayer.unityMessage.OnPlaybackStateChanged(mPlayerId, playbackState);
            }

            @Override
            public void onSurfaceSizeChanged(int width, int height) {
                if (width > 0 && height > 0 && (width != mVideoWidth || height != mVideoHeight)) {
                    mVideoWidth = width;
                    mVideoHeight = height;
                    notifyVideoInfoReady();
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                Log.e(TAG, "onPlayerError playerId=" + mPlayerId + ", code=" + error.getErrorCodeName(), error);
            }
        });
    }

    private void notifyVideoInfoReady() {
        if (mPlayer == null) {
            return;
        }
        if (mDuration <= 0) {
            mDuration = mPlayer.getDuration();
        }
        if (mVideoWidth <= 0 || mVideoHeight <= 0) {
            Format format = mPlayer.getVideoFormat();
            if (format != null && format.width > 0 && format.height > 0) {
                mVideoWidth = format.width;
                mVideoHeight = format.height;
            }
        }
        UnityExoPlayer.unityMessage.OnVideoInfoReady(mPlayerId, mDuration, mVideoWidth, mVideoHeight);
    }

    public boolean HasValidSurface() {
        return mPlayer != null && mSurface != null && mSurface.isValid();
    }

    public void SetUrl(String newUrl) {
        mUrl = newUrl;
    }

    public void SwitchUrl(String newUrl) {
        if (mSurface == null || !mSurface.isValid()) {
            Log.w(TAG, "SwitchUrl aborted: mSurface is invalid, playerId=" + mPlayerId);
            return;
        }

        mMainHandler.removeCallbacks(mPositionPoller);

        mUrl = newUrl;
        mReadyToPlay = false;
        mIsSeeking = false;
        mDuration = 0;
        mVideoWidth = 0;
        mVideoHeight = 0;

        Uri uri = ParseFilePath();
        DataSource.Factory dataSourceFactory = buildDataSourceFactory(mContext, uri);
        MediaSource videoSource = buildMediaSource(uri, dataSourceFactory);
        Log.d(TAG, "SwitchUrl playing " + mUrl + " uri: " + uri.toString());
        if (mPlayer == null) {
            Prepare(mSurface);
            return;
        }

        // 先 stop() 停止当前解码管线（保留 Surface 绑定），再设置新 MediaSource 并 prepare()
        mPlayer.stop();
        mPlayer.setMediaSource(videoSource);
        mPlayer.prepare();
        mPlayer.setPlayWhenReady(true);

        mMainHandler.post(mPositionPoller);
    }

    public void Play() {
        if (mPlayer != null) {
            if (mPlayer.getPlaybackState() == Player.STATE_ENDED) {
                mPlayer.seekTo(0);
            }
            mPlayer.setPlayWhenReady(true);
        }
    }

    public void Pause() {
        if (mPlayer != null) {
            mPlayer.setPlayWhenReady(false);
        }
    }

    public void Stop() {
        Log.d(TAG, "Stop playerId=" + mPlayerId);
        mMainHandler.removeCallbacks(mPositionPoller);
        if (mPlayer != null) {
            mPlayer.stop();
            mPlayer.clearVideoSurface();
            mPlayer.release();
            mPlayer = null;
        }
        if (mSurface != null) {
            try {
                mSurface.release();
            } catch (Exception e) {
                Log.w(TAG, "mSurface.release() " + e.getMessage());
            }
            mSurface = null;
        }
    }

    public void Seek(final double percent) {
        if (mPlayer == null || mDuration <= 0) {
            return;
        }
        mIsSeeking = true;
        long timeInMilliseconds = (long) (mDuration * percent);
        mPlayer.seekTo(timeInMilliseconds);
        UnityExoPlayer.unityMessage.OnPositionUpdate(mPlayerId, timeInMilliseconds);
    }

    public DataSource.Factory buildDataSourceFactory(Context context, Uri uri) {
        return new DefaultDataSource.Factory(context, buildHttpDataSourceFactory());
    }

    public static HttpDataSource.Factory buildHttpDataSourceFactory() {
        return new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(10_000)
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent(DEFAULT_CHROME_UA);
    }

    private MediaSource buildMediaSource(Uri uri, DataSource.Factory dataSourceFactory) {
        ExtractorsFactory combinedExtractorsFactory = new ExtractorsFactory() {
            private final DefaultExtractorsFactory defaultFactory = new DefaultExtractorsFactory();

            @Override
            public Extractor[] createExtractors() {
                Extractor[] defaults = defaultFactory.createExtractors();
                ArrayList<Extractor> list = new ArrayList<>(defaults.length + 1);
                // 优先放入自定义的 FlvExtractor（支持 H.264 + H.265 CodecID=12）
                list.add(new FlvExtractor());
                // 过滤掉 ExoPlayer 官方内置的 FlvExtractor，避免被抢占 sniff
                for (Extractor ext : defaults) {
                    if (!(ext instanceof androidx.media3.extractor.flv.FlvExtractor)) {
                        list.add(ext);
                    }
                }
                return list.toArray(new Extractor[0]);
            }

            @Override
            public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
                return createExtractors();
            }
        };

        DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(dataSourceFactory, combinedExtractorsFactory);
        return mediaSourceFactory.createMediaSource(MediaItem.fromUri(uri));
    }


    private Uri ParseFilePath() {
        Uri uri = Uri.parse(mUrl);

        if (mUrl.startsWith("jar:file:")) {
            if (mUrl.contains(".apk")) {
                uri = new Uri.Builder().scheme("asset").path(mUrl.substring(mUrl.indexOf("/assets/") + "/assets/".length())).build();
            } else if (mUrl.contains(".obb")) {
                String obbPath = mUrl.substring(11, mUrl.indexOf(".obb") + 4);

                StorageManager sm = (StorageManager) mContext.getSystemService(Context.STORAGE_SERVICE);
                if (!sm.isObbMounted(obbPath)) {
                    sm.mountObb(obbPath, null, new OnObbStateChangeListener() {
                        @Override
                        public void onObbStateChange(String path, int state) {
                            super.onObbStateChange(path, state);
                        }
                    });
                }

                uri = new Uri.Builder().scheme("file").path(sm.getMountedObbPath(obbPath) + mUrl.substring(mUrl.indexOf(".obb") + 5)).build();
            }
        }

        return uri;
    }
}
