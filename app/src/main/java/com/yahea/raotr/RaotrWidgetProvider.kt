package com.yahea.raotr

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews

class RaotrWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_REFRESH = "com.yahea.raotr.WIDGET_SOFT_REFRESH"
        const val ACTION_WIDGET_RECONNECT = "com.yahea.raotr.WIDGET_RECONNECT"

        fun refreshAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, RaotrWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                for (id in ids) {
                    updateOne(context, mgr, id)
                }
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_raotr)
            val st = AppRuntime.currentState()

            val statusLabel = when {
                !st.wifiConnected -> "بدون Wi-Fi"
                st.internetOnline && st.currentPingMs > 0 -> "متصل ${st.currentPingMs}ms"
                else -> "فحص الاتصال"
            }
            val color = when {
                !st.wifiConnected -> Color.parseColor("#94A3B8")
                st.internetOnline -> Color.parseColor("#10B981")
                else -> Color.parseColor("#F59E0B")
            }

            views.setTextViewText(R.id.widget_status, statusLabel)
            views.setTextColor(R.id.widget_status, color)

            val openIntent = PendingIntent.getActivity(
                context,
                100,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_title, openIntent)

            val refreshIntent = PendingIntent.getBroadcast(
                context,
                101,
                Intent(context, RaotrWidgetProvider::class.java).apply { action = ACTION_WIDGET_REFRESH },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshIntent)

            val reconnectIntent = PendingIntent.getBroadcast(
                context,
                102,
                Intent(context, RaotrWidgetProvider::class.java).apply { action = ACTION_WIDGET_RECONNECT },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_btn_reconnect, reconnectIntent)

            mgr.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateOne(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_REFRESH -> KeepAliveService.triggerSoftRefresh(context)
            ACTION_WIDGET_RECONNECT -> KeepAliveService.triggerReconnect(context)
        }
    }
}
