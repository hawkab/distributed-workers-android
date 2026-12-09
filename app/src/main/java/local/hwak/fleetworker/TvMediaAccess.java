package local.hwak.fleetworker;

import android.service.notification.NotificationListenerService;

/** System grant used to observe media sessions. The manifest excludes all notification types. */
public final class TvMediaAccess extends NotificationListenerService {
    @Override public void onListenerConnected() { WorkerService.mediaAccessChanged(); }
    @Override public void onListenerDisconnected() { WorkerService.mediaAccessChanged(); }
}
