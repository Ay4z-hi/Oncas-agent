package com.ahian.agent.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.ahian.agent.voice.AhianWakeService

/**
 * Quick Settings tile. One tap turns Ahian listening on or off from any app, straight
 * from the notification shade. A long press opens the Ahian app.
 */
class AhianTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        AhianWakeService.toggle(this)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val listening = AhianWakeService.isRunning
        tile.state = if (listening) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Ahian"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (listening) "Listening" else "Off"
        }
        tile.updateTile()
    }

}
