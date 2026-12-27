package vn.leha.airlink

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/**
 * Android Quick Settings Tile allowing 1-tap activation of LEHA AirLink background receiver & Dropzone.
 */
@RequiresApi(Build.VERSION_CODES.N)
class QuickShareTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (PhoneFileServer.isRunning()) {
            // Already active -> open MainActivity directly into Instant Dropzone
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("open_quick_links", true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = android.app.PendingIntent.getActivity(
                    this,
                    4010,
                    intent,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } else {
            PhoneFileServer.start(applicationContext)
            NearbyRadarManager.startBleRadar(applicationContext)
            refreshTile()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val active = PhoneFileServer.isRunning()
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "LEHA AirLink"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Ready to receive" else "Tap to enable"
        }
        tile.updateTile()
    }
}
