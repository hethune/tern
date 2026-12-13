package dev.surgebridge.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.google.gson.Gson
import dev.surgebridge.core.RuntimeOverrides
import dev.surgebridge.core.RoutingMode
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val text: String,
    val overrides: RuntimeOverrides = RuntimeOverrides(),
    val resources: Map<String, CachedResource> = emptyMap(),
    val updatedAt: Long = System.currentTimeMillis()
)
data class CachedResource(val text: String, val fetchedAt: Long)

/** One atomically replaced, encrypted document per profile. Never persist compiled JSON. */
class ProfileStore(private val context: Context) {
    companion object { private val lock = Any() }
    private val directory by lazy { File(context.noBackupFilesDir, "profiles").apply { mkdirs() } }
    private val selection by lazy { context.getSharedPreferences("profile-selection", Context.MODE_PRIVATE) }
    private val gson by lazy { Gson() }
    private val alias = "surgebridge.profiles.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun list(): List<SavedProfile> = synchronized(lock) { directory.listFiles().orEmpty()
        .filter { it.extension == "enc" }.map { read(it.nameWithoutExtension) }.sortedByDescending { it.updatedAt } }

    /** Only the opaque local ID is cached. Older installations have no selection hint. */
    fun initial(activeId: String?): SavedProfile? = synchronized(lock) {
        val preferred = listOfNotNull(activeId, selection.getString("selected", null))
            .firstOrNull { validId.matches(it) && path(it).isFile }
        if (preferred != null) read(preferred) else list().firstOrNull()
    }

    fun rememberSelection(id: String) {
        if (selection.getString("selected", null) != id) selection.edit().putString("selected", id).apply()
    }

    fun read(id: String): SavedProfile = synchronized(lock) {
        val bytes = AtomicFile(path(id)).readFully()
        require(bytes.size > 29 && bytes[0] == 1.toByte()) { "配置存储格式损坏" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        gson.fromJson(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8), SavedProfile::class.java)
    }
    fun save(profile: SavedProfile): Unit = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(gson.toJson(profile).toByteArray(Charsets.UTF_8))
        val file = AtomicFile(path(profile.id))
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
    }
    fun saveRouting(id: String, mode: RoutingMode, target: String?): SavedProfile = synchronized(lock) {
        val current = read(id)
        current.copy(overrides = current.overrides.copy(mode = mode, globalTarget = target),
            updatedAt = System.currentTimeMillis()).also(::save)
    }
    fun compareAndSave(expected: SavedProfile, replacement: SavedProfile): Boolean = synchronized(lock) {
        if (read(expected.id) != expected) false else { save(replacement); true }
    }
    private val validId = Regex("[a-zA-Z0-9-]{1,80}")
    private fun path(id: String): File {
        require(validId.matches(id))
        return File(directory, "$id.enc")
    }
}
