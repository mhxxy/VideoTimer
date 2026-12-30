package cn.orca.vtimer;

import android.service.notification.NotificationListenerService;

/**
 * Identity used by MediaSessionManager. No notification callbacks, notification
 * queries, content inspection or persistence are needed by the timer.
 */
public final class SessionAccess extends NotificationListenerService {}
