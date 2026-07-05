package com.venom.grindmate.tile

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.venom.grindmate.R
import com.venom.grindmate.service.GrindForegroundService

/**
 * Quick Settings tile that summons KRIX from anywhere — pull down the shade, tap once, and
 * KRIX appears for an on-demand chat. This is the low-friction "summon from any screen"
 * entry point (no extra permission needed, unlike a swipe gesture which would require an
 * accessibility service).
 *
 * Reuses the exact same path as the widget's Talk button: start the foreground service with
 * ACTION_SUMMON_KRIX. The tile click is a user interaction, so starting the foreground
 * service from here is allowed. KRIX still needs the "Display over other apps" permission to
 * actually appear; if it's missing the summon is a no-op (handled gracefully in the overlay).
 */
@RequiresApi(Build.VERSION_CODES.N)
class KrixTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        // Reflect whether KRIX is currently active so the tile reads as on/off at a glance.
        qsTile?.apply {
            state = if (GrindForegroundService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                icon = Icon.createWithResource(this@KrixTileService, R.drawable.ic_stat_grind)
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        runCatching {
            ContextCompat.startForegroundService(
                this, GrindForegroundService.buildSummonIntent(this)
            )
        }
        // Briefly flip the tile active for feedback; onStartListening re-syncs the real state.
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            updateTile()
        }
    }
}
