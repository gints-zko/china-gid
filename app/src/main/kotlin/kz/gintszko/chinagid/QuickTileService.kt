package kz.gintszko.chinagid

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Плитка «Китай-Гид» в шторке: включает и выключает плавающие значки. */
class QuickTileService : TileService() {

    override fun onStartListening() = setState(CaptureService.instance != null)

    override fun onClick() {
        if (CaptureService.instance != null) {
            CaptureService.stop(this)
            setState(false)
            return
        }
        // Системное окно согласия на запись экрана Android показывает при каждом запуске; приложение откроется ненадолго
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("tile_start", true)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }

    private fun setState(on: Boolean) {
        qsTile?.apply { state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE; updateTile() }
    }

    companion object {
        fun refresh(ctx: Context) {
            try { requestListeningState(ctx, ComponentName(ctx, QuickTileService::class.java)) } catch (e: Exception) { }
        }
    }
}
