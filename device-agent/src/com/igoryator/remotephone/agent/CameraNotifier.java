package com.igoryator.remotephone.agent;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide singleton listener on abstract Unix socket `remote_phone_cam_ctrl` for open/close
 * notifications from Redroid's patched ExternalCameraDeviceSession HAL:
 *   byte[0]: facing (0=BACK /dev/video50, 1=FRONT /dev/video51)
 *   byte[1]: active (1=OPEN, 0=CLOSE)
 *
 * Kept alive across client reconnects so the abstract socket never hits EADDRINUSE, and remembers
 * the currently open camera so a reconnecting client immediately starts streaming if needed.
 */
public final class CameraNotifier {

    public static final String SOCKET_NAME = "remote_phone_cam_ctrl";

    public interface Listener {
        void onCameraRequest(int facing, boolean active);
    }

    private volatile Listener listener;
    private volatile int activeFacing = -1;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private LocalServerSocket serverSocket;
    private Thread thread;

    public CameraNotifier() {
    }

    public void setListener(Listener listener) {
        this.listener = listener;
        int cur = this.activeFacing;
        if (listener != null && cur >= 0) {
            System.err.println("[CameraNotifier] Replaying active camera facing=" + cur + " to new session");
            listener.onCameraRequest(cur, true);
        }
    }

    public void start() {
        if (!running.compareAndSet(false, true)) return;
        thread = new Thread(() -> {
            try {
                serverSocket = new LocalServerSocket(SOCKET_NAME);
                System.err.println("[CameraNotifier] Listening on localabstract:" + SOCKET_NAME);
                byte[] buf = new byte[4];
                while (running.get()) {
                    LocalSocket conn = serverSocket.accept();
                    try {
                        InputStream is = conn.getInputStream();
                        int n = is.read(buf);
                        if (n >= 2) {
                            int facing = buf[0] & 0xFF;
                            boolean active = (buf[1] & 0xFF) != 0;
                            if (active) {
                                activeFacing = facing;
                            } else if (activeFacing == facing) {
                                activeFacing = -1;
                            }
                            System.err.println("[CameraNotifier] HAL event: facing=" + facing + " active=" + active);
                            Listener l = this.listener;
                            if (l != null) {
                                l.onCameraRequest(facing, active);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try { conn.close(); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                if (running.get()) {
                    System.err.println("[CameraNotifier] Error: " + t);
                }
            } finally {
                closeSocket();
            }
        }, "CameraNotifier");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running.set(false);
        closeSocket();
        if (thread != null) {
            thread.interrupt();
            try { thread.join(300); } catch (InterruptedException ignored) {}
            thread = null;
        }
    }

    private void closeSocket() {
        LocalServerSocket s = serverSocket;
        serverSocket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }
}
