package ai.opencode.feature.system.notifications

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationPermissionTests {
    @Test
    fun api31FollowsTheSystemNotificationSetting() {
        assertEquals(
            NotificationPermission.Enabled,
            resolveNotificationPermission(31, notificationsEnabled = true, postNotificationsGranted = false, asked = false),
        )
        assertEquals(
            NotificationPermission.Disabled,
            resolveNotificationPermission(31, notificationsEnabled = false, postNotificationsGranted = false, asked = false),
        )
        assertEquals(
            NotificationPermission.Disabled,
            resolveNotificationPermission(32, notificationsEnabled = false, postNotificationsGranted = true, asked = true),
        )
    }

    @Test
    fun api33KeepsTheRuntimePermissionFlow() {
        assertEquals(
            NotificationPermission.Enabled,
            resolveNotificationPermission(33, notificationsEnabled = true, postNotificationsGranted = true, asked = false),
        )
        assertEquals(
            NotificationPermission.NotDetermined,
            resolveNotificationPermission(33, notificationsEnabled = true, postNotificationsGranted = false, asked = false),
        )
        assertEquals(
            NotificationPermission.Disabled,
            resolveNotificationPermission(33, notificationsEnabled = true, postNotificationsGranted = false, asked = true),
        )
        assertEquals(
            NotificationPermission.Disabled,
            resolveNotificationPermission(33, notificationsEnabled = false, postNotificationsGranted = true, asked = true),
        )
    }
}
