package am.amsoft.carmode

import android.service.notification.NotificationListenerService

/**
 * Does nothing by itself. Having notification access enabled for it is what lets
 * [android.media.session.MediaSessionManager.getActiveSessions] return Yandex Music's session,
 * so CarModeService can press Play on it directly, in the background.
 */
class MediaListener : NotificationListenerService()
