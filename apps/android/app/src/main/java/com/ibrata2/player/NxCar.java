package com.ibrata2.player;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The car service of Yunovo head units (NXOS — the Pioneer Y6 and its brothers).
 * Their steering-wheel buttons do not reach other apps as keys: the service tells
 * the app that is "active" through a callback. Same link as in IBRA TUBE:
 *  - when IBRA PLAYER plays, it tells the service "a media app is playing" (source 9),
 *  - the service then calls back with handlePlayer status 7 (next) / 6 (previous),
 *  - when the unit's own radio / music / Bluetooth takes over, IBRA PLAYER pauses.
 * On other head units the service is missing and nothing here does anything.
 */
final class NxCar {
    private static final String PKG = "cn.yunovo.nxos.carservice";
    private static final String ACTION = "action.cn.yunovo.nxos.carservice";
    private static final String SERVICE = "cn.yunovo.nxos.carservice.INxCarService";
    private static final String CALLBACK = "cn.yunovo.nxos.carservice.INxCallback";

    static final int SRC_MEDIA_APP = 9;      // a music app: the wheel's next/previous are sent to it
    static final int SRC_OTHER_MEDIA = 17;   // an app the screen doesn't know that plays sound
    static final int ST_PLAY = 1, ST_PAUSE = 3, ST_STOP = 4;
    private static final int CMD_PREV = 6, CMD_NEXT = 7;

    private static final String[] IDS = {
            "AudioPolicyModule.handlePlayer", "AudioPolicyModule.handlePlayerOnlyCallback",
            "AudioPolicyModule.requestActive",
    };

    private static volatile IBinder remote;
    private static Context app;
    private static boolean binding;
    private static volatile int mySource;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private NxCar() {}

    static boolean installed(Context c) {
        try { c.getPackageManager().getPackageInfo(PKG, 0); return true; } catch (Throwable t) { return false; }
    }

    static boolean available() {
        IBinder r = remote;
        return r != null && r.isBinderAlive();
    }

    /** The service calls this with every change (the id is inside the bundle). */
    private static final Binder CALLBACK_BINDER = new Binder() {
        @Override protected boolean onTransact(int code, @NonNull Parcel data, @Nullable Parcel reply, int flags) {
            if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(CALLBACK); return true; }
            if (code != 1) {
                try { return super.onTransact(code, data, reply, flags); } catch (Exception e) { return false; }
            }
            data.enforceInterface(CALLBACK);
            if (data.readInt() == 0) return true;
            final Bundle b = Bundle.CREATOR.createFromParcel(data);
            b.setClassLoader(NxCar.class.getClassLoader());
            final String id = b.getString("id");
            if (id != null) MAIN.post(() -> onEvent(id, b));
            return true;
        }
    };

    private static final ServiceConnection CONN = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            remote = b;
            binding = false;
            register();
            // already playing when the link came up: take the wheel now
            if (PlaybackService.isPlaying()) mediaStarted();
        }
        @Override public void onServiceDisconnected(ComponentName n) { remote = null; }
        @Override public void onBindingDied(ComponentName n) {
            remote = null;
            binding = false;
            if (app != null) connect(app);
        }
    };

    static void connect(Context c) {
        app = c.getApplicationContext();
        if (available() || binding || !installed(c)) return;
        try {
            binding = app.bindService(new Intent(ACTION).setPackage(PKG), CONN, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            binding = false;
        }
    }

    // ---------- calls to the service ----------

    private static void cmd(String id, Bundle b) {
        IBinder r = remote;
        if (r == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(SERVICE);
            p.writeString(id);
            p.writeInt(1);
            b.writeToParcel(p, 0);
            r.transact(1, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            p.recycle();
        }
    }

    private static void register() {
        IBinder r = remote;
        if (r == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(SERVICE);
            p.writeStringArray(IDS);
            p.writeStrongBinder(CALLBACK_BINDER);
            p.writeInt(1);
            r.transact(3, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            p.recycle();
        }
    }

    private static void active(int source, int status) {
        if (remote == null) return;
        if (status == ST_PLAY) mySource = source;
        else if (mySource == source) mySource = 0;
        Bundle b = new Bundle();
        b.putInt("source", source);
        b.putInt("status", status);
        cmd("AudioPolicyModule.requestActive", b);
    }

    /** Our music or video started: the wheel's buttons come to IBRA PLAYER. */
    static void mediaStarted() { active(SRC_MEDIA_APP, ST_PLAY); }

    /** Paused: the unit may give the wheel back to its own players. */
    static void mediaPaused() { if (mySource == SRC_MEDIA_APP) active(SRC_MEDIA_APP, ST_PAUSE); }

    // ---------- messages from the service ----------

    private static void onEvent(String id, Bundle b) {
        switch (id) {
            case "AudioPolicyModule.handlePlayer":
            case "AudioPolicyModule.handlePlayerOnlyCallback": {
                int src = b.getInt("inputSource", b.getInt("targetSource", -1));
                int st = b.getInt("status", b.getInt("cmd", -1));
                // the screen calls an app it doesn't know "other media" (17) and only tells the listeners
                boolean forUs = (src == mySource && src != 0)
                        || ((src == SRC_MEDIA_APP || src == SRC_OTHER_MEDIA) && PlaybackService.isRunning());
                if (!forUs || app == null) return;
                int key = st == CMD_NEXT ? KeyEvent.KEYCODE_MEDIA_NEXT : st == CMD_PREV ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : -1;
                if (key < 0) return;
                // the same press may also arrive as a media key: keep one
                if (!KeyBus.accept(new KeyEvent(KeyEvent.ACTION_DOWN, key))) return;
                KeyBus.dispatch(app, key, "car service (Yunovo)");
                break;
            }
            case "AudioPolicyModule.requestActive": {
                // the unit's own players took over (radio, music, movies, Bluetooth): pause.
                // 9 and 17 can be us, so never stop for those.
                int src = b.getInt("source", -1), st = b.getInt("status", -1);
                if (st == ST_PLAY && (src == 1 || src == 4 || src == 6 || src == 7 || src == 8) && src != mySource) {
                    mySource = 0;
                    if (app != null && PlaybackService.isPlaying()) PlaybackService.runAction(app, "pause");
                }
                break;
            }
            default:
                break;
        }
    }
}
