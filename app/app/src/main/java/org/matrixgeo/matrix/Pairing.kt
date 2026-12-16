package org.matrixgeo.matrix

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Код связывания, который одно устройство показывает QR-кодом, а второе открывает
 * системной камерой как ссылку matrixgeo://pair. В коде адрес сервера, Matrix ID и
 * роль показавшего и одноразовый секрет.
 *
 * Секрет на сервер не попадает: им подписываются эмодзи сверки (SAS), и подписи
 * уходят собеседнику вместо того, чтобы человек сравнивал эмодзи глазами. Подделать
 * подпись может только тот, кто видел код на экране.
 */
data class PairingCode(
    val homeserver: String,
    val userId: String,
    val role: Role,
    val secret: ByteArray,
) {
    fun toUri(): String = buildString {
        append("$SCHEME://$HOST?v=$VERSION")
        append("&hs=").append(enc(homeserver))
        append("&u=").append(enc(userId))
        append("&r=").append(role.name.lowercase())
        append("&s=").append(B64.encodeToString(secret))
    }

    // Секрет не попадает ни в журнал, ни в отладочный вывод состояния.
    override fun toString() = "PairingCode($homeserver, $userId, $role)"

    override fun equals(other: Any?) = other is PairingCode && other.homeserver == homeserver &&
        other.userId == userId && other.role == role && MessageDigest.isEqual(other.secret, secret)

    override fun hashCode() = (homeserver.hashCode() * 31 + userId.hashCode()) * 31 + role.hashCode()

    companion object {
        const val SCHEME = "matrixgeo"
        const val HOST = "pair"
        private const val VERSION = "1"
        const val SECRET_BYTES = 16

        private val B64 = Base64.getUrlEncoder().withoutPadding()

        fun newSecret(random: SecureRandom = SecureRandom()) = ByteArray(SECRET_BYTES).also(random::nextBytes)

        /** null, если ссылка не код связывания этой версии или в ней чего-то не хватает. */
        fun parse(uri: String): PairingCode? {
            val u = try {
                URI(uri)
            } catch (e: Exception) {
                return null
            }
            if (u.scheme != SCHEME || u.host != HOST) return null
            val q = u.rawQuery?.split('&')?.mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to dec(part.substring(i + 1))
            }?.toMap() ?: return null
            if (q["v"] != VERSION) return null
            val hs = q["hs"]?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
            val user = q["u"]?.takeIf { USER_ID.matches(it) } ?: return null
            val role = Role.entries.firstOrNull { it.name.lowercase() == q["r"] } ?: return null
            val secret = try {
                Base64.getUrlDecoder().decode(q["s"] ?: return null)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (secret.size != SECRET_BYTES) return null
            return PairingCode(hs, user, role, secret)
        }

        private val USER_ID = Regex("^@[^:\\s]+:[^\\s]+$")

        // Варианты с Charset появились только в Android 13, minSdk ниже.
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")
    }
}

/**
 * Подпись эмодзи сверки секретом из кода. В подпись входят сторона (показал код
 * или открыл его) и оба Matrix ID: без стороны посредник вернул бы устройству его
 * же подпись под видом ответа собеседника.
 */
object PairingMac {
    enum class Side { SHOWER, SCANNER }

    /** Событие комнаты с подписью, шифруется как любое событие комнаты. */
    const val EVENT_TYPE = "org.matrixgeo.pair"

    fun compute(secret: ByteArray, side: Side, showerUser: String, scannerUser: String, sas: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val msg = listOf("org.matrixgeo.pair.v1", side.name, showerUser, scannerUser, sas).joinToString("\n")
        return Base64.getEncoder().encodeToString(mac.doFinal(msg.toByteArray(Charsets.UTF_8)))
    }

    /** Сравнение за постоянное время, чтобы по задержке нельзя было подбирать подпись. */
    fun matches(expected: String, received: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), received.toByteArray(Charsets.US_ASCII))
}
