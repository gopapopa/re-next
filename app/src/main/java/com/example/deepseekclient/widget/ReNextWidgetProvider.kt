package com.example.deepseekclient.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.example.deepseekclient.MainActivity
import com.example.deepseekclient.R

object ReNextWidgetActions {
    const val EXTRA_ACTION = "renext_widget_action"
    const val ACTION_NEW_CHAT = "new_chat"
    const val ACTION_TEMP_CHAT = "temp_chat"
    const val ACTION_LIVE_VOICE = "live_voice"
}

class ReNextWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    private fun updateWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_renext)
        views.setOnClickPendingIntent(
            R.id.widget_new_chat,
            buildActionPendingIntent(context, ReNextWidgetActions.ACTION_NEW_CHAT, 1001)
        )
        views.setOnClickPendingIntent(
            R.id.widget_temp_chat,
            buildActionPendingIntent(context, ReNextWidgetActions.ACTION_TEMP_CHAT, 1002)
        )
        views.setOnClickPendingIntent(
            R.id.widget_live_voice,
            buildActionPendingIntent(context, ReNextWidgetActions.ACTION_LIVE_VOICE, 1003)
        )
        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    private fun buildActionPendingIntent(
        context: Context,
        action: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ReNextWidgetActions.EXTRA_ACTION, action)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
