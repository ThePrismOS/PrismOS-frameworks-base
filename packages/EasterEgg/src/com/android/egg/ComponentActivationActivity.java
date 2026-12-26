/*
 * Copyright (C) 2026 ThePrismOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.egg;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * Custom PrismOS Android Easter Egg launched from PlatLogoActivity.
 * Displays the cat image fullscreen and plays the bundled audio track.
 */
public class ComponentActivationActivity extends Activity {
    private static final String TAG = "EasterEgg";
    private static final String IMAGE_PATH = "/system/media/prism_cat_egg.jpg";
    private static final String AUDIO_PATH = "/system/media/prism_cat_song.ogg";

    private MediaPlayer mPlayer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        final ImageView image = new ImageView(this);
        final int imgRes = getResources().getIdentifier("prism_cat_egg", "drawable", getPackageName());
        if (imgRes != 0) {
            image.setImageResource(imgRes);
        } else {
            final Bitmap bmp = BitmapFactory.decodeFile(IMAGE_PATH);
            if (bmp != null) {
                image.setImageBitmap(bmp);
            } else {
                Log.e(TAG, "Easter Egg image not found at " + IMAGE_PATH);
            }
        }
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        root.addView(image);

        root.setOnClickListener(v -> {
            if (mPlayer == null) {
                return;
            }
            if (mPlayer.isPlaying()) {
                mPlayer.pause();
            } else {
                mPlayer.start();
            }
        });

        setContentView(root);
        hideSystemBars();
        startMusic();
    }

    private void hideSystemBars() {
        final View decor = getWindow().getDecorView();
        final WindowInsetsController controller = decor.getWindowInsetsController();
        if (controller != null) {
            controller.hide(WindowInsets.Type.systemBars());
            controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    private void startMusic() {
        releasePlayer();
        try {
            final int audRes = getResources().getIdentifier("prism_cat_song", "raw", getPackageName());
            if (audRes != 0) {
                mPlayer = MediaPlayer.create(this, audRes);
                if (mPlayer != null) {
                    mPlayer.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build());
                    mPlayer.setLooping(true);
                    mPlayer.start();
                }
            } else {
                mPlayer = new MediaPlayer();
                mPlayer.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                mPlayer.setDataSource(AUDIO_PATH);
                mPlayer.setLooping(true);
                mPlayer.prepare();
                mPlayer.start();
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start Easter Egg audio", t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        if (mPlayer != null && !mPlayer.isPlaying()) {
            mPlayer.start();
        }
    }

    @Override
    protected void onPause() {
        if (mPlayer != null && mPlayer.isPlaying()) {
            mPlayer.pause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releasePlayer();
        super.onDestroy();
    }

    private void releasePlayer() {
        if (mPlayer != null) {
            try {
                mPlayer.stop();
            } catch (IllegalStateException ignored) {
            }
            mPlayer.release();
            mPlayer = null;
        }
    }
}
