package dev.surgebridge.app

import android.content.Context
import android.util.AtomicFile
import com.google.gson.JsonParser
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/** Verify against the packaged manifest, even when an older app left a partial file. */
internal class GeoipAssets(private val context: Context) {
    private val hashes by lazy {
        context.assets.open("geoip/source.json").bufferedReader().use {
            JsonParser.parseReader(it).asJsonObject.getAsJsonObject("files")
        }
    }

    fun materialize(name: String): File = synchronized(lock) {
        require(validName.matches(name))
        val hash = hashes[name]?.asString ?: throw FileNotFoundException(name)
        val target = File(context.noBackupFilesDir, name)
        val expected = hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val file = AtomicFile(target)
        val digest = MessageDigest.getInstance("SHA-256")
        if (target.isFile && file.openRead().use { digest.digest(it.readBytes()) }.contentEquals(expected)) {
            return target
        }
        val bytes = context.assets.open("geoip/$name").use { it.readBytes() }
        check(digest.digest(bytes).contentEquals(expected)) { "GeoIP asset failed integrity check" }
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        target
    }

    private companion object {
        val lock = Any()
        val validName = Regex("geoip-[a-z]{2}\\.srs")
    }
}
