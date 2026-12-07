package com.carlospeter.ytdrive.core

import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class CodecException(message: String) : Exception(message)

const val FPS = 30
const val HEADER_FRAMES = 30
const val GROUP = 32
const val HEADER_COLS = 96
const val HEADER_ROWS = 54
private const val TAG_BYTES = 17
private const val GCM_TAG = 16
private const val MAX_NAME_BYTES = 220
const val MAX_VIDEO_BYTES = 3_500_000_000L

/** A video layout. Every data bit is one black or white 8x8 pixel cell. */
enum class Profile(val id: Int, val width: Int, val height: Int, val bitrate: Int) {
    UHD(1, 3840, 2160, 40_000_000),
    FHD(2, 1920, 1080, 10_000_000);

    val cols get() = width / 8
    val rows get() = height / 8
    val rawBytes get() = cols * rows / 8
    val codewords get() = rawBytes / 255
    /** Bytes carried by one data frame (ciphertext included). */
    val wireChunk get() = codewords * 223 - TAG_BYTES
    fun plainChunk(encrypted: Boolean) = if (encrypted) wireChunk - GCM_TAG else wireChunk

    companion object {
        fun of(id: Int) = entries.firstOrNull { it.id == id } ?: throw CodecException("Unknown video profile")
    }
}

object Whitening {
    private val mask = ByteArray(16200).also {
        var x = 0x2545F491
        for (i in it.indices) {
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            it[i] = (x ushr 24).toByte()
        }
    }

    fun apply(data: ByteArray) {
        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i].toInt()).toByte()
    }
}

/** Splits data over RS codewords and interleaves them so a damaged patch is shared between all. */
class Block(private val rs: ReedSolomon, private val count: Int, private val rawSize: Int) {
    val dataSize = count * rs.k

    fun encode(data: ByteArray): ByteArray {
        val raw = ByteArray(rawSize)
        val cw = ByteArray(255)
        for (j in 0 until count) {
            System.arraycopy(data, j * rs.k, cw, 0, rs.k)
            rs.encode(cw)
            for (i in 0 until 255) raw[i * count + j] = cw[i]
        }
        Whitening.apply(raw)
        return raw
    }

    /** Returns null when any codeword is damaged beyond repair. Modifies raw. */
    fun decode(raw: ByteArray): ByteArray? {
        Whitening.apply(raw)
        val data = ByteArray(dataSize)
        val cw = ByteArray(255)
        for (j in 0 until count) {
            for (i in 0 until 255) cw[i] = raw[i * count + j]
            if (!rs.decode(cw)) return null
            System.arraycopy(cw, 0, data, j * rs.k, rs.k)
        }
        return data
    }
}

private val headerBlock = Block(ReedSolomon(64), 2, HEADER_COLS * HEADER_ROWS / 8)
private val dataRs = ReedSolomon(32)
fun dataBlock(p: Profile) = Block(dataRs, p.codewords, p.rawBytes)

data class Header(
    val profile: Profile,
    val encrypted: Boolean,
    val partIndex: Int,
    val partCount: Int,
    val fileId: Long,
    val fileSize: Long,
    val partOffset: Long,
    val partLength: Long,
    val sha256: ByteArray,
    val salt: ByteArray,
    val verifier: ByteArray,
    val name: String,
) {
    val dataFrames: Int
        get() {
            val c = profile.plainChunk(encrypted)
            return ((partLength + c - 1) / c).toInt()
        }
    val totalFrames get() = HEADER_FRAMES + dataFrames + (dataFrames + GROUP - 1) / GROUP

    fun toFrame(): ByteArray {
        val nameBytes = trimName(name)
        val buf = ByteBuffer.allocate(headerBlock.dataSize)
        buf.putInt(MAGIC).put(1).put(profile.id.toByte()).put(if (encrypted) 1 else 0)
        buf.putShort(partIndex.toShort()).putShort(partCount.toShort())
        buf.putLong(fileId).putLong(fileSize).putLong(partOffset).putLong(partLength)
        buf.put(sha256).put(salt).put(verifier)
        buf.putShort(nameBytes.size.toShort()).put(nameBytes)
        val crc = CRC32().apply { update(buf.array(), 0, buf.position()) }
        buf.putInt(crc.value.toInt())
        return headerBlock.encode(buf.array())
    }

    companion object {
        private const val MAGIC = 0x59544448 // "YTDH"

        private fun trimName(name: String): ByteArray {
            var n = name
            while (n.toByteArray().size > MAX_NAME_BYTES) {
                val dot = n.lastIndexOf('.')
                n = if (dot > 1 && n.length - dot < 20) n.substring(0, dot - 1) + n.substring(dot) else n.dropLast(1)
            }
            return n.toByteArray()
        }

        fun parse(raw: ByteArray): Header? {
            val data = headerBlock.decode(raw) ?: return null
            val buf = ByteBuffer.wrap(data)
            if (buf.int != MAGIC || buf.get().toInt() != 1) return null
            val profileId = buf.get().toInt()
            val encrypted = buf.get().toInt() == 1
            val partIndex = buf.short.toInt() and 0xffff
            val partCount = buf.short.toInt() and 0xffff
            val fileId = buf.long
            val size = buf.long
            val offset = buf.long
            val length = buf.long
            val sha = ByteArray(32).also { buf.get(it) }
            val salt = ByteArray(16).also { buf.get(it) }
            val verifier = ByteArray(16).also { buf.get(it) }
            val nameLen = buf.short.toInt() and 0xffff
            if (nameLen > MAX_NAME_BYTES) return null
            val name = ByteArray(nameLen).also { buf.get(it) }
            val crc = CRC32().apply { update(data, 0, buf.position()) }
            if (buf.int != crc.value.toInt()) return null
            if (partCount < 1 || partIndex >= partCount || offset < 0 || length < 0 || offset + length > size) return null
            return Header(Profile.of(profileId), encrypted, partIndex, partCount, fileId, size, offset, length,
                sha, salt, verifier, String(name))
        }
    }
}

class Keys private constructor(private val key: SecretKeySpec) {
    val verifier: ByteArray
        get() = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key.encoded, "HmacSHA256"))
            doFinal("ytdrive-verify".toByteArray()).copyOf(16)
        }

    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    private fun init(mode: Int, h: Header, index: Int) {
        val nonce = ByteBuffer.allocate(12).putInt(h.partIndex).putLong(index.toLong()).array()
        cipher.init(mode, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(ByteBuffer.allocate(24).putLong(h.fileId).putLong(h.fileSize).putLong(h.partOffset).array())
    }

    fun seal(h: Header, index: Int, plain: ByteArray, len: Int): ByteArray {
        init(Cipher.ENCRYPT_MODE, h, index)
        return cipher.doFinal(plain, 0, len)
    }

    fun open(h: Header, index: Int, sealed: ByteArray, len: Int): ByteArray {
        init(Cipher.DECRYPT_MODE, h, index)
        return cipher.doFinal(sealed, 0, len)
    }

    companion object {
        fun derive(password: String, salt: ByteArray): Keys {
            val spec = PBEKeySpec(password.toCharArray(), salt, 200_000, 256)
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return Keys(SecretKeySpec(bytes, "AES"))
        }
    }
}

data class Part(val offset: Long, val length: Long)

fun planParts(size: Long, profile: Profile, encrypted: Boolean, longParts: Boolean): List<Part> {
    val bySize = MAX_VIDEO_BYTES * 8 / profile.bitrate
    // 14 minutes stays under YouTube's 15 minute limit for unverified accounts.
    val seconds = if (longParts) bySize else minOf(14L * 60, bySize)
    val frames = seconds * FPS - HEADER_FRAMES
    val dataFrames = frames * GROUP / (GROUP + 1) - 1
    val perPart = dataFrames * profile.plainChunk(encrypted)
    val count = maxOf(1L, (size + perPart - 1) / perPart)
    if (count > 65535) throw CodecException("File is too large")
    return (0 until count).map { Part(it * perPart, minOf(perPart, size - it * perPart)) }
}

private fun frame(p: Profile, block: Block, h: Header, type: Int, index: Int, payload: ByteArray): ByteArray {
    val data = ByteArray(block.dataSize)
    val buf = ByteBuffer.wrap(data)
    buf.put('Y'.code.toByte()).put(type.toByte()).putShort(h.partIndex.toShort())
    buf.putInt(h.fileId.toInt()).putInt(index)
    val crcAt = buf.position()
    buf.putInt(0)
    check(buf.position() + 1 <= TAG_BYTES)
    System.arraycopy(payload, 0, data, TAG_BYTES, p.wireChunk)
    val crc = CRC32().apply {
        update(data, 0, crcAt)
        update(data, TAG_BYTES, p.wireChunk)
    }
    buf.putInt(crcAt, crc.value.toInt())
    return block.encode(data)
}

private const val DATA = 1
private const val PARITY = 2

private fun xorInto(target: ByteArray, source: ByteArray) {
    for (i in target.indices) target[i] = (target[i].toInt() xor source[i].toInt()).toByte()
}

/**
 * Streams one part into frames while holding only one chunk in memory.
 * [read] must fill exactly the requested number of bytes.
 */
class PartEncoder(private val h: Header, private val keys: Keys?) {
    private val p = h.profile
    private val block = dataBlock(p)

    fun encode(read: (ByteArray, Int) -> Unit, emitHeader: (ByteArray, Int) -> Unit, emitData: (ByteArray) -> Unit) {
        emitHeader(h.toFrame(), HEADER_FRAMES)
        val plainSize = p.plainChunk(h.encrypted)
        val plain = ByteArray(plainSize)
        val wire = ByteArray(p.wireChunk)
        val parity = ByteArray(p.wireChunk)
        var left = h.partLength
        for (i in 0 until h.dataFrames) {
            val n = minOf(left, plainSize.toLong()).toInt()
            read(plain, n)
            left -= n
            wire.fill(0)
            if (keys != null) {
                val sealed = keys.seal(h, i, plain, n)
                System.arraycopy(sealed, 0, wire, 0, sealed.size)
            } else System.arraycopy(plain, 0, wire, 0, n)
            xorInto(parity, wire)
            emitData(frame(p, block, h, DATA, i, wire))
            if (i % GROUP == GROUP - 1 || i == h.dataFrames - 1) {
                emitData(frame(p, block, h, PARITY, i / GROUP, parity))
                parity.fill(0)
            }
        }
    }
}

/** Collects the data frames of one part; [write] receives (absolute file offset, bytes, length). */
class PartDecoder(
    val h: Header,
    private val keys: Keys?,
    private val write: (Long, ByteArray, Int) -> Unit,
) {
    private val p = h.profile
    private val block = dataBlock(p)
    private val seen = java.util.BitSet(h.dataFrames)
    private var count = 0

    private class Group(size: Int) {
        val acc = ByteArray(size)
        var have = 0
        var parity: ByteArray? = null
    }

    private val groups = HashMap<Int, Group>()

    val complete get() = count == h.dataFrames
    val missing get() = h.dataFrames - count
    val received get() = count

    fun feed(raw: ByteArray) {
        val data = block.decode(raw) ?: return
        val buf = ByteBuffer.wrap(data)
        if (buf.get() != 'Y'.code.toByte()) return
        val type = buf.get().toInt()
        if (buf.short.toInt() and 0xffff != h.partIndex || buf.int != h.fileId.toInt()) return
        val index = buf.int
        val crcAt = buf.position()
        val expected = buf.int
        val crc = CRC32().apply {
            update(data, 0, crcAt)
            update(data, TAG_BYTES, p.wireChunk)
        }
        if (crc.value.toInt() != expected) return
        val payload = data.copyOfRange(TAG_BYTES, TAG_BYTES + p.wireChunk)
        if (type == DATA && index in 0 until h.dataFrames && !seen[index]) {
            accept(index, payload)
            val g = index / GROUP
            val group = groups.getOrPut(g) { Group(p.wireChunk) }
            xorInto(group.acc, payload)
            group.have++
            recover(g)
        } else if (type == PARITY && index >= 0 && index * GROUP < h.dataFrames) {
            if (groupComplete(index)) return
            groups.getOrPut(index) { Group(p.wireChunk) }.parity = payload
            recover(index)
        }
    }

    private fun range(g: Int) = g * GROUP until minOf((g + 1) * GROUP, h.dataFrames)
    private fun groupComplete(g: Int) = range(g).all { seen[it] }

    private fun recover(g: Int) {
        val group = groups[g] ?: return
        val size = range(g).count()
        if (group.have == size) {
            groups.remove(g)
            return
        }
        val parity = group.parity ?: return
        if (group.have != size - 1) return
        val index = range(g).first { !seen[it] }
        xorInto(parity, group.acc)
        accept(index, parity)
        groups.remove(g)
    }

    private fun accept(index: Int, wire: ByteArray) {
        val plainSize = p.plainChunk(h.encrypted)
        val offset = index.toLong() * plainSize
        val n = minOf(plainSize.toLong(), h.partLength - offset).toInt()
        val plain = if (keys != null) {
            try {
                keys.open(h, index, wire, n + GCM_TAG)
            } catch (e: javax.crypto.AEADBadTagException) {
                throw CodecException("Decryption failed: the video data does not match this password")
            }
        } else wire
        write(h.partOffset + offset, plain, n)
        seen.set(index)
        count++
    }
}

/** Reads cell values from a luma plane, using only the centre of each cell. */
fun sampleCells(y: ByteArray, stride: Int, left: Int, top: Int, width: Int, height: Int, cols: Int, rows: Int): ByteArray {
    val out = ByteArray(cols * rows / 8)
    val rx = (width / cols) / 4
    val ry = (height / rows) / 4
    var bit = 0
    for (r in 0 until rows) {
        val cy = top + ((2 * r + 1).toLong() * height / (2 * rows)).toInt()
        val y0 = maxOf(top, cy - ry)
        val y1 = minOf(top + height - 1, maxOf(cy + ry - 1, y0))
        for (c in 0 until cols) {
            val cx = left + ((2 * c + 1).toLong() * width / (2 * cols)).toInt()
            val x0 = maxOf(left, cx - rx)
            val x1 = minOf(left + width - 1, maxOf(cx + rx - 1, x0))
            var sum = 0
            for (py in y0..y1) {
                val base = py * stride
                for (px in x0..x1) sum += y[base + px].toInt() and 255
            }
            if (sum > 126 * (y1 - y0 + 1) * (x1 - x0 + 1)) {
                out[bit ushr 3] = (out[bit ushr 3].toInt() or (128 ushr (bit and 7))).toByte()
            }
            bit++
        }
    }
    return out
}

/** Paints cells into a luma plane one pixel row at a time. */
fun renderRow(raw: ByteArray, cols: Int, cellRow: Int, cellWidth: Int, line: ByteArray) {
    var bit = cellRow * cols
    var x = 0
    for (c in 0 until cols) {
        val on = (raw[bit ushr 3].toInt() and (128 ushr (bit and 7))) != 0
        line.fill(if (on) 235.toByte() else 16, x, x + cellWidth)
        x += cellWidth
        bit++
    }
}
