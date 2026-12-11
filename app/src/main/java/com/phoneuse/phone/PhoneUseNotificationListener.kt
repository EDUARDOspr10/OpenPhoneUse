package com.phoneuse.phone

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class PhoneUseNotificationListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val labels = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() {
        instance = this
        prune()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        prune()
    }

    private fun prune() {
        scope.launch {
            try {
                NotificationStore.get(applicationContext).prune()
            } catch (e: Exception) {
                Log.w(TAG, "pruning notifications failed", e)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        val key = sbn?.key ?: return
        replyActions.remove(key)
        if (reason !in GONE_REASONS) return
        scope.launch {
            try {
                NotificationStore.get(applicationContext).markRemoved(listOf(key))
            } catch (e: Exception) {
                Log.w(TAG, "marking a notification removed failed", e)
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.let { stored(it) } ?: return
        extractReplyAction(sbn, n)
        com.phoneuse.routine.RoutineEngine.onNotification(n.packageName, n.title, n.text, n.postedAt)
        com.phoneuse.proactive.ProactiveSystem.onPhoneEvent(applicationContext)
        scope.launch {
            try {
                NotificationStore.get(applicationContext).add(n)
                com.phoneuse.understand.UnderstandScheduler.kick(applicationContext)
                com.phoneuse.app.MessageWatcher.onNewNotification(
                    context = applicationContext,
                    packageName = n.packageName,
                    appLabel = n.appLabel,
                    sender = n.title,
                    message = n.text,
                    notificationKey = n.key
                )
            } catch (e: Exception) {
                Log.w(TAG, "storing a notification failed", e)
            }
        }
    }

    private fun extractReplyAction(sbn: StatusBarNotification, stored: StoredNotification) {
        val actions = sbn.notification?.actions ?: return
        for (action in actions) {
            val remoteInputs = action.remoteInputs ?: continue
            val textInput = remoteInputs.firstOrNull { it.allowFreeFormInput } ?: remoteInputs.firstOrNull()
            if (textInput != null && action.actionIntent != null) {
                val entry = ReplyActionEntry(
                    key = stored.key,
                    packageName = stored.packageName,
                    sender = stored.title,
                    pendingIntent = action.actionIntent,
                    remoteInput = textInput,
                    postedAt = stored.postedAt
                )
                replyActions[stored.key] = entry
                replyActionsBySender["${stored.packageName}:${stored.title.lowercase()}"] = entry
                break
            }
        }
    }

    private fun stored(sbn: StatusBarNotification): StoredNotification? {
        val n = sbn.notification ?: return null
        if (sbn.packageName == packageName) return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (sbn.isOngoing || n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return null
        if (n.visibility == Notification.VISIBILITY_SECRET) return null
        val extras = n.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return null
        val both = title + "\n" + text
        return StoredNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = label(sbn.packageName),
            title = SmsParsers.maskCodes(title, both),
            text = SmsParsers.maskCodes(text, both),
            postedAt = sbn.postTime,
            group = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false),
        )
    }

    private fun label(pkg: String): String = labels.getOrPut(pkg) {
        try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

        fun replyToNotification(query: String, replyText: String): Result<String> {
            val ctx = instance?.applicationContext
                ?: return Result.failure(IllegalStateException("Serviço de notificações desconectado."))
            val cleanQuery = query.trim().lowercase()
            val entry = replyActions[query.trim()]
                ?: replyActionsBySender.entries.firstOrNull { (k, v) ->
                    k.contains(cleanQuery) || v.sender.lowercase().contains(cleanQuery)
                }?.value
                ?: return Result.failure(IllegalStateException("Nenhuma notificação com resposta rápida encontrada para '$query'."))

            return try {
                val intent = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(entry.remoteInput.resultKey, replyText)
                RemoteInput.addResultsToIntent(arrayOf(entry.remoteInput), intent, bundle)
                entry.pendingIntent.send(ctx, 0, intent)
                replyActions.remove(entry.key)
                Result.success("Resposta enviada com sucesso para ${entry.sender} (${entry.packageName}).")
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        fun enabled(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        fun replyToNotification(context: Context, query: String, replyText: String): Result<String> {
            val cleanQuery = query.trim().lowercase()
            val entry = replyActions[query.trim()]
                ?: replyActionsBySender.entries.firstOrNull { (k, v) ->
                    k.contains(cleanQuery) || v.sender.lowercase().contains(cleanQuery)
                }?.value
                ?: return Result.failure(IllegalStateException("Nenhuma notificação com resposta rápida encontrada para '$query'."))

            return try {
                val intent = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(entry.remoteInput.resultKey, replyText)
                RemoteInput.addResultsToIntent(arrayOf(entry.remoteInput), intent, bundle)
                entry.pendingIntent.send(context, 0, intent)
                replyActions.remove(entry.key)
                Result.success("Resposta enviada com sucesso para ${entry.sender} (${entry.packageName}).")
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        fun cancel(keys: List<String>) {
            val listener = instance ?: return
            try {
                listener.cancelNotifications(keys.toTypedArray())
            } catch (e: SecurityException) {
                Log.w(TAG, "cancel failed", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "cancel failed", e)
            }
        }
    }
}
