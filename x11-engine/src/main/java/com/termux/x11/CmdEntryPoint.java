// SPDX-License-Identifier: GPL-3.0-or-later OR LicenseRef-AlwaysPossible-Commercial

package com.termux.x11;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

/**
 * ABI-compatible JNI server entry point registered by upstream GPL-3.0 libXlorie.so.
 * Hosts the real X11 server thread listening on $TMPDIR/.X11-unix/X0.
 */
public class CmdEntryPoint {
    public interface Listener {
        void onConnectionKnock();
        void onFatalError(String message);
    }

    private final Listener listener;

    public CmdEntryPoint(Listener listener) {
        this.listener = listener;
    }

    public native boolean start(String[] args);
    public native void windowChanged(Surface surface);
    public native void cursorWindowChanged(Surface surface);
    public native ParcelFileDescriptor getXConnection();
    public native ParcelFileDescriptor getLogcatOutput();
    public native void reportFatalError(String message);
    public native void requestRedraw();
    public static native boolean connected();

    // Invoked from libXlorie native server thread
    @SuppressWarnings("unused")
    void sendBroadcast() {
        if (listener != null) {
            listener.onConnectionKnock();
        }
    }

    @SuppressWarnings("unused")
    void sendBroadcastDelayed() {
        if (listener != null) {
            listener.onConnectionKnock();
        }
    }

    @SuppressWarnings("unused")
    void setDocumentTag(String tag) {
        // Unused in embedded rootless mode.
    }
}
