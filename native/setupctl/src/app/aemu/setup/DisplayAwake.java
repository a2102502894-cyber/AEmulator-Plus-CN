package app.aemu.setup;

import android.content.Context;
import android.os.Looper;
import android.os.PowerManager;

/** Keeps the guest display on until the VM stops its helper process. */
public final class DisplayAwake {
    private DisplayAwake() {}

    @SuppressWarnings("deprecation")
    public static void main(String[] args) throws Exception {
        Looper.prepare();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        // A window flag in the host cannot prevent a timeout in the guest's lock screen.
        PowerManager.WakeLock lock = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "AEmulator:DisplayAwake");
        lock.acquire();
        System.out.println("Guest display wake lock acquired");
        try {
            Looper.loop();
        } finally {
            lock.release();
        }
    }
}
