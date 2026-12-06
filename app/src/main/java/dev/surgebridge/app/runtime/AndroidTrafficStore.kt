package dev.surgebridge.app.runtime

import android.content.Context
import android.provider.Settings

internal class AndroidTrafficStore(context: Context) : TrafficStore {
    private val preferences = context.getSharedPreferences("vpn-traffic", Context.MODE_PRIVATE)
    override val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    override fun load(): TrafficCheckpoint? {
        if (!preferences.contains("boot")) return null
        return TrafficCheckpoint(preferences.getInt("boot", -1), preferences.getBoolean("partial", true),
            preferences.getLong("bootUp", 0), preferences.getLong("bootDown", 0),
            preferences.getBoolean("hasSession", false), preferences.getLong("sessionUp", 0),
            preferences.getLong("sessionDown", 0))
    }

    override fun save(checkpoint: TrafficCheckpoint): Boolean = preferences.edit()
        .putInt("boot", checkpoint.boot).putBoolean("partial", checkpoint.partialBoot)
        .putLong("bootUp", checkpoint.bootUpload).putLong("bootDown", checkpoint.bootDownload)
        .putBoolean("hasSession", checkpoint.hasSession)
        .putLong("sessionUp", checkpoint.sessionUpload).putLong("sessionDown", checkpoint.sessionDownload)
        .commit()
}
