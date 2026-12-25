package com.eazaz.ezplayer

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption for private videos.
 * Videos: AES-256 in CTR mode, so the player can jump to any second without decrypting the rest.
 * Keys, names and thumbnails: AES-256-GCM, which also detects a wrong password.
 */
object Crypto {
    const val HEADER = 24                       // "EZPV0001" + 16 byte start counter
    private val magic = "EZPV0001".toByteArray(Charsets.US_ASCII)
    private val rnd = SecureRandom()
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"   // no I, L, O, 0, 1

    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    fun id(): String = random(12).joinToString("") { "%02x".format(it) }

    fun recoveryCode(): String =
        (0 until 16).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("").chunked(4).joinToString("-")

    fun cleanCode(s: String): String = s.uppercase().filter { it in ALPHABET }

    fun derive(secret: String, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(secret.toCharArray(), salt, rounds, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun seal(key: ByteArray, plain: ByteArray): ByteArray {
        val iv = random(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return iv + c.doFinal(plain)
    }

    /** Throws when the key is wrong or the data was changed. */
    fun open(key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }

    /** A cipher ready to work from byte [offset] of the video. */
    fun ctr(key: ByteArray, iv: ByteArray, offset: Long): Cipher {
        val ctr = iv.copyOf()
        var carry = offset / 16
        var i = 15
        while (i >= 0 && carry != 0L) {
            val s = (ctr[i].toLong() and 0xff) + (carry and 0xff)
            ctr[i] = s.toByte()
            carry = (carry ushr 8) + (s ushr 8)
            i--
        }
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ctr))
        val skip = (offset % 16).toInt()
        if (skip > 0) c.update(ByteArray(skip))
        return c
    }

    fun readIv(f: RandomAccessFile): ByteArray {
        f.seek(0)
        val h = ByteArray(HEADER)
        f.readFully(h)
        if (!h.copyOf(8).contentEquals(magic)) throw IOException("Not a locked video")
        return h.copyOfRange(8, HEADER)
    }

    private fun pump(i: InputStream, o: OutputStream?, c: Cipher?, before: MessageDigest?, after: MessageDigest?, step: (Long) -> Unit) {
        val buf = ByteArray(1 shl 20)
        val out = ByteArray(buf.size + 64)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            before?.update(buf, 0, n)
            val m = if (c != null) c.update(buf, 0, n, out, 0) else n
            val b = if (c != null) out else buf
            after?.update(b, 0, m)
            o?.write(b, 0, m)
            step(n.toLong())
        }
    }

    /** Encrypts [src] to [dst], then reads [dst] back and proves that it decrypts to the same video. */
    fun lock(key: ByteArray, src: File, dst: File, progress: (Float) -> Unit) {
        val iv = random(16)
        for (k in 12..15) iv[k] = 0
        val total = maxOf(1L, src.length() * 2)
        var done = 0L
        val step = { n: Long -> done += n; progress(minOf(1f, done.toFloat() / total)) }
        val first = MessageDigest.getInstance("SHA-256")
        java.io.FileOutputStream(dst).use { fo ->
            fo.write(magic)
            fo.write(iv)
            src.inputStream().use { pump(it, fo, ctr(key, iv, 0), first, null, step) }
            fo.flush()
            fo.fd.sync()
        }
        val second = MessageDigest.getInstance("SHA-256")
        dst.inputStream().use { i ->
            var left = HEADER.toLong()
            while (left > 0) left -= i.skip(left).also { if (it <= 0) throw IOException("Copy is incomplete") }
            pump(i, null, ctr(key, iv, 0), null, second, step)
        }
        if (!first.digest().contentEquals(second.digest())) throw IOException("The locked copy did not match")
    }

    fun unlock(key: ByteArray, src: File, dst: File, progress: (Float) -> Unit) {
        val iv = RandomAccessFile(src, "r").use { readIv(it) }
        val total = maxOf(1L, src.length() - HEADER)
        var done = 0L
        java.io.FileOutputStream(dst).use { fo ->
            src.inputStream().use { i ->
                var left = HEADER.toLong()
                while (left > 0) left -= i.skip(left).also { if (it <= 0) throw IOException("File is damaged") }
                pump(i, fo, ctr(key, iv, 0), null, null) { n -> done += n; progress(minOf(1f, done.toFloat() / total)) }
            }
            fo.flush()
            fo.fd.sync()
        }
        if (dst.length() != src.length() - HEADER) throw IOException("Restored file is incomplete")
    }
}
