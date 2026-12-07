import com.carlospeter.ytdrive.core.*
import java.io.*
import java.security.MessageDigest
import java.util.Random

// Usage: test unit | encode <in> <gray-out> <profile> [password] | decode <gray-in> <w> <h> <out> [password]
fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

fun render(raw: ByteArray, cols: Int, rows: Int, w: Int, h: Int): ByteArray {
    val img = ByteArray(w * h)
    val line = ByteArray(w)
    for (r in 0 until rows) {
        renderRow(raw, cols, r, w / cols, line)
        for (k in 0 until h / rows) System.arraycopy(line, 0, img, (r * (h / rows) + k) * w, w)
    }
    return img
}

fun encode(data: ByteArray, p: Profile, pass: String?, emit: (ByteArray) -> Unit, drop: Set<Int> = emptySet()) {
    val salt = ByteArray(16).also { Random(5).nextBytes(it) }
    val keys = pass?.let { Keys.derive(it, salt) }
    for ((i, part) in planParts(data.size.toLong(), p, keys != null, false).withIndex()) {
        val h = Header(p, keys != null, i, planParts(data.size.toLong(), p, keys != null, false).size, 0x1234567890L,
            data.size.toLong(), part.offset, part.length, sha(data), salt, keys?.verifier ?: ByteArray(16), "test.bin")
        val input = ByteArrayInputStream(data, part.offset.toInt(), part.length.toInt())
        var n = 0
        PartEncoder(h, keys).encode({ b, len -> var o = 0; while (o < len) o += input.read(b, o, len - o) },
            { raw, times -> val img = render(raw, HEADER_COLS, HEADER_ROWS, p.width, p.height); repeat(times) { emit(img) } },
            { raw -> if (n++ !in drop) emit(render(raw, p.cols, p.rows, p.width, p.height)) })
    }
}

class Receiver(val w: Int, val h: Int, val pass: String?) {
    var header: Header? = null
    var dec: PartDecoder? = null
    var out = ByteArray(0)
    fun frame(y: ByteArray) {
        val d = dec
        if (d == null) {
            val hd = Header.parse(sampleCells(y, w, 0, 0, w, h, HEADER_COLS, HEADER_ROWS)) ?: return
            header = hd
            out = ByteArray(hd.fileSize.toInt())
            val keys = if (hd.encrypted) Keys.derive(pass!!, hd.salt) else null
            if (keys != null) check(keys.verifier.contentEquals(hd.verifier)) { "wrong password" }
            dec = PartDecoder(hd, keys) { off, b, n -> System.arraycopy(b, 0, out, off.toInt(), n) }
        } else d.feed(sampleCells(y, w, 0, 0, w, h, d.h.profile.cols, d.h.profile.rows))
    }
    fun verify() = dec != null && dec!!.complete && sha(out).contentEquals(header!!.sha256)
}

fun main(a: Array<String>) {
    when (a[0]) {
        "unit" -> unit()
        "encode" -> BufferedOutputStream(FileOutputStream(a[2]), 1 shl 20).use { o ->
            encode(File(a[1]).readBytes(), Profile.valueOf(a[3]), a.getOrNull(4), { o.write(it) })
        }
        "decode" -> {
            val w = a[2].toInt(); val h = a[3].toInt()
            val r = Receiver(w, h, a.getOrNull(5))
            val buf = ByteArray(w * h)
            DataInputStream(BufferedInputStream(FileInputStream(a[1]), 1 shl 20)).use { s ->
                while (true) { try { s.readFully(buf) } catch (e: EOFException) { break }; r.frame(buf) }
            }
            println("header=${r.header != null} frames=${r.dec?.received}/${r.header?.dataFrames} verified=${r.verify()}")
            if (r.verify()) File(a[4]).writeBytes(r.out)
        }
    }
}

fun unit() {
    val rnd = Random(1)
    for (nsym in listOf(32, 64)) {
        val rs = ReedSolomon(nsym)
        repeat(3000) { t ->
            val cw = ByteArray(255).also { rnd.nextBytes(it) }
            rs.encode(cw)
            val orig = cw.copyOf()
            val errors = t % (nsym / 2 + 1)
            val pos = (0 until 255).shuffled(rnd).take(errors)
            for (i in pos) cw[i] = (cw[i].toInt() xor (1 + rnd.nextInt(255))).toByte()
            check(rs.decode(cw) && cw.contentEquals(orig)) { "rs $nsym with $errors errors" }
        }
        var falseOk = 0
        repeat(300) {
            val cw = ByteArray(255).also { rnd.nextBytes(it) }
            if (rs.decode(cw)) falseOk++
        }
        check(falseOk == 0)
    }
    println("reed-solomon ok")
    // planParts covers the whole file, with parts inside the frame and size limits
    for (p in Profile.entries) for (enc in listOf(false, true)) for (long in listOf(false, true)) {
        for (size in listOf(0L, 1L, 500_000_000L, 20_000_000_000L)) {
            val parts = planParts(size, p, enc, long)
            check(parts.sumOf { it.length } == size)
            val h = Header(p, enc, 0, 1, 1, parts[0].length, 0, parts[0].length, ByteArray(32), ByteArray(16), ByteArray(16), "x")
            val secs = h.totalFrames / FPS
            check(secs * p.bitrate / 8 <= MAX_VIDEO_BYTES) { "size $p $secs" }
            if (!long) check(secs < 15 * 60)
        }
    }
    println("part planning ok")
    val long = "ملف طويل جدا ".repeat(40) + ".zip"
    val h = Header(Profile.FHD, false, 0, 1, 7, 10, 0, 10, ByteArray(32), ByteArray(16), ByteArray(16), long)
    val back = Header.parse(h.toFrame())!!
    check(back.name.endsWith(".zip") && back.fileSize == 10L)
    println("header ok")
    for (pass in listOf(null, "secret")) {
        val data = ByteArray(Profile.FHD.wireChunk * 70 + 123).also { rnd.nextBytes(it) }
        for ((drop, expect) in listOf(emptySet<Int>() to true, setOf(3, 40, 73) to true, setOf(32) to true, setOf(3, 4) to false)) {
            val r = Receiver(1920, 1080, pass)
            encode(data, Profile.FHD, pass, { r.frame(it) }, drop)
            check(r.verify() == expect) { "pass=$pass drop=$drop got ${r.dec?.missing}" }
        }
    }
    val r = Receiver(1920, 1080, null)
    encode(ByteArray(0), Profile.FHD, null, { r.frame(it) })
    check(r.verify())
    println("round trip, encryption, lost-frame recovery, empty file ok")
}
