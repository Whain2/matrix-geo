package org.matrixgeo.matrix

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Role { SENDER, OBSERVER }

/**
 * Всё, что нужно, чтобы поднять клиента после перезапуска процесса без повторного
 * входа: токен, устройство, ключ хранилища SDK и настройки роли.
 *
 * Повторный вход создал бы новое устройство Matrix, и собеседнику пришлось бы
 * заново доверять ему и раздавать ключи комнаты.
 */
data class Profile(
    val homeserverUrl: String,
    val userId: String,
    val deviceId: String,
    val accessToken: String,
    val refreshToken: String?,
    // Каталог хранилища SDK внутри filesDir/sessions, свой на каждый вход.
    val storeDir: String,
    // Ключ шифрования SQLite-хранилища SDK, 32 случайных байта.
    val storeKey: ByteArray,
    val role: Role,
    val peerUserId: String,
    val roomId: String?,
) {
    // Сгенерированная строка data class вывела бы токены и ключ хранилища в журнал.
    override fun toString() = "Profile(userId=$userId, deviceId=$deviceId, role=$role, roomId=$roomId)"
}

/**
 * Профиль хранится одним файлом в noBackupFilesDir, зашифрованным ключом AES-GCM
 * из Android Keystore. Ключ из Keystore не извлекается, поэтому копия файла без
 * самого устройства бесполезна.
 */
class SessionStore(context: Context) {
    private val file = File(context.noBackupFilesDir, "profile.bin")

    /**
     * Профиль или null, если его нет. Файл удаляется, только когда он точно
     * нечитаем: не сошёлся тег AES-GCM (файл повреждён или ключ в Keystore
     * пересоздан) или содержимое не разбирается. Сбой самого Keystore уходит
     * исключением: он бывает разовым, а удалённый профиль означает новый вход и
     * новое устройство.
     */
    fun load(): Profile? {
        if (!file.exists()) return null
        return try {
            fromJson(JSONObject(String(decrypt(file.readBytes()), Charsets.UTF_8)))
        } catch (e: Exception) {
            val unreadable = e is AEADBadTagException || e is JSONException ||
                e is IllegalArgumentException || e is IndexOutOfBoundsException
            if (!unreadable) throw e
            Log.w(TAG, "профиль не читается, удаляется", e)
            file.delete()
            null
        }
    }

    fun save(profile: Profile) {
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(encrypt(toJson(profile).toString().toByteArray(Charsets.UTF_8)))
        // Запись через временный файл: обрыв посередине не оставит битый профиль.
        check(tmp.renameTo(file)) { "не удалось записать $file" }
    }

    fun clear() {
        file.delete()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    private fun decrypt(data: ByteArray): ByteArray {
        val ivLen = data[0].toInt()
        val iv = data.copyOfRange(1, 1 + ivLen)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return cipher.doFinal(data, 1 + ivLen, data.size - 1 - ivLen)
    }

    private fun toJson(p: Profile) = JSONObject()
        .put("homeserverUrl", p.homeserverUrl)
        .put("userId", p.userId)
        .put("deviceId", p.deviceId)
        .put("accessToken", p.accessToken)
        .put("refreshToken", p.refreshToken ?: JSONObject.NULL)
        .put("storeDir", p.storeDir)
        .put("storeKey", Base64.getEncoder().encodeToString(p.storeKey))
        .put("role", p.role.name)
        .put("peerUserId", p.peerUserId)
        .put("roomId", p.roomId ?: JSONObject.NULL)

    private fun fromJson(o: JSONObject) = Profile(
        homeserverUrl = o.getString("homeserverUrl"),
        userId = o.getString("userId"),
        deviceId = o.getString("deviceId"),
        accessToken = o.getString("accessToken"),
        refreshToken = o.optStringOrNull("refreshToken"),
        storeDir = o.getString("storeDir"),
        storeKey = Base64.getDecoder().decode(o.getString("storeKey")),
        role = Role.valueOf(o.getString("role")),
        peerUserId = o.getString("peerUserId"),
        roomId = o.optStringOrNull("roomId"),
    )

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else getString(name)

    private companion object {
        const val TAG = "SessionStore"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "matrixgeo-profile"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
