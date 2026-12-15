package org.matrixgeo.push

import org.matrixgeo.GeoApp
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/** Точка входа UnifiedPush: библиотека connector вызывает её из своего приёмника. */
class PushServiceImpl : PushService() {
    private val push: PushController get() = (application as GeoApp).push

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) = push.onNewEndpoint(endpoint.url)

    override fun onMessage(message: PushMessage, instance: String) = push.onMessage(message.content)

    override fun onRegistrationFailed(reason: FailedReason, instance: String) = push.onRegistrationFailed(reason)

    override fun onUnregistered(instance: String) = push.onUnregistered()
}
