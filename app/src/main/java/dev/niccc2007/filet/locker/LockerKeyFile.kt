package dev.niccc2007.filet.locker

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The Locker's `key` file: the Locker's one random key, sealed several ways, one per slot.
 *
 * ```
 * "FLKK", version 2, slot count, then per slot:
 *   kind, flags (tied, first format), rounds, salt, the Locker's key sealed under that slot's key
 * ```
 *
 * A password slot opens with the password (stretched by PBKDF2, then mixed with this phone's
 * secure chip when tied - see [LockerBind]); a recovery slot opens with the recovery code. Every
 * slot seals the same key, so files never change when a slot is added, replaced or removed.
 *
 * Everything that steers a slot - its kind, whether it is tied, its rounds and its salt - is bound
 * into its seal. Bug identified here: in the first format the rounds sat in clear and nothing
 * covered them, so anything able to write the folder could lower them to one and leave every
 * later password change protected by a single round. Now a changed field fails the slot.
 *
 * The first format (version 1, one untied password slot) is read forever. Its slot can only be
 * sealed again with the password, so until the password is next set it is carried into the new
 * file as it is, marked as first-format, and adding a recovery key does not have to ask for it.
 */
object LockerKeyFile {

    enum class Kind(val code: Int) {
        PASSWORD(1),
        RECOVERY(2),
        ;

        companion object {
            fun of(code: Int): Kind = entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Locker key slot $code")
        }
    }

    /**
     * One way in.
     *
     * @param legacy read from a version 1 file, whose seal binds only a fixed label.
     */
    class Slot(
        val kind: Kind,
        val tied: Boolean,
        val rounds: Int,
        val salt: ByteArray,
        val sealed: ByteArray,
        val legacy: Boolean = false,
    ) {
        /** What this slot's seal is bound to. */
        fun aad(): ByteArray = if (legacy) LEGACY_AAD else aadOf(kind, tied, rounds, salt)
    }

    fun aadOf(kind: Kind, tied: Boolean, rounds: Int, salt: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { o ->
            o.write(AAD)
            o.writeByte(kind.code)
            o.writeBoolean(tied)
            o.writeInt(rounds)
            o.writeInt(salt.size)
            o.write(salt)
        }
        return out.toByteArray()
    }

    fun encode(slots: List<Slot>): ByteArray {
        require(slots.size in 1..MAX_SLOTS) { "Locker key slot count" }
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { o ->
            o.writeInt(MAGIC)
            o.writeInt(2)
            o.writeInt(slots.size)
            for (s in slots) {
                require(if (s.kind == Kind.PASSWORD) s.rounds in 1..MAX_ROUNDS else s.rounds == 0) {
                    "Locker key rounds"
                }
                require(s.salt.size in 1..1024 && s.sealed.size in 1..4096) { "Locker key field" }
                o.writeByte(s.kind.code)
                o.writeByte((if (s.tied) 1 else 0) or (if (s.legacy) 2 else 0))
                o.writeInt(s.rounds)
                o.writeInt(s.salt.size)
                o.write(s.salt)
                o.writeInt(s.sealed.size)
                o.write(s.sealed)
            }
        }
        return out.toByteArray()
    }

    /** The slots in [raw]; throws [IllegalArgumentException] when it is not a Locker key at all. */
    fun decode(raw: ByteArray): List<Slot> = DataInputStream(ByteArrayInputStream(raw)).use { i ->
        require(i.readInt() == MAGIC) { "not a Locker key" }
        when (val version = i.readInt()) {
            1 -> {
                val rounds = i.readInt().also { require(it in 1..MAX_ROUNDS) { "Locker key rounds" } }
                val salt = bytes(i, 1024)
                val sealed = bytes(i, 4096)
                listOf(Slot(Kind.PASSWORD, tied = false, rounds = rounds, salt = salt, sealed = sealed, legacy = true))
            }
            2 -> {
                val n = i.readInt().also { require(it in 1..MAX_SLOTS) { "Locker key slots" } }
                List(n) {
                    val kind = Kind.of(i.readUnsignedByte())
                    val flags = i.readUnsignedByte()
                    require(flags and 3.inv() == 0) { "Locker key slot flags" }
                    val rounds = i.readInt()
                    require(if (kind == Kind.PASSWORD) rounds in 1..MAX_ROUNDS else rounds == 0) {
                        "Locker key rounds"
                    }
                    Slot(kind, flags and 1 != 0, rounds, bytes(i, 1024), bytes(i, 4096), legacy = flags and 2 != 0)
                }
            }
            else -> throw IllegalArgumentException("Locker key version $version")
        }
    }

    private fun bytes(i: DataInputStream, max: Int): ByteArray = ByteArray(i.readInt().also { require(it in 1..max) { "Locker key field" } }).also { i.readFully(it) }

    /** Upper bound for imported password slots; prevents hostile backups forcing extreme KDF work. */
    internal const val MAX_ROUNDS = 2_000_000
    internal const val MAX_SLOTS = 16

    /** "FLKK". */
    const val MAGIC = 0x464c4b4b
    private val AAD = "filet-locker-key-2".toByteArray()
    private val LEGACY_AAD = "filet-locker-key".toByteArray()
}
