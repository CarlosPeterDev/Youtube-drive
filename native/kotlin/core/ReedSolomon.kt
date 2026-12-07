package com.carlospeter.ytdrive.core

/** Reed-Solomon over GF(256), polynomial 0x11d, codeword length 255. */
class ReedSolomon(val nsym: Int) {
    val k = 255 - nsym
    private val gen: IntArray

    init {
        var g = intArrayOf(1)
        for (i in 0 until nsym) {
            val next = IntArray(g.size + 1)
            for (j in g.indices) {
                next[j] = next[j] xor g[j]
                next[j + 1] = next[j + 1] xor mul(g[j], EXP[i])
            }
            g = next
        }
        gen = g
    }

    /** cw[0 until k] holds data; fills cw[k until 255] with parity. */
    fun encode(cw: ByteArray) {
        val par = IntArray(nsym)
        for (i in 0 until k) {
            val f = (cw[i].toInt() and 255) xor par[0]
            System.arraycopy(par, 1, par, 0, nsym - 1)
            par[nsym - 1] = 0
            if (f != 0) {
                val lf = LOG[f]
                for (j in 0 until nsym) if (gen[j + 1] != 0) par[j] = par[j] xor EXP[lf + LOG[gen[j + 1]]]
            }
        }
        for (j in 0 until nsym) cw[k + j] = par[j].toByte()
    }

    private fun syndromes(cw: ByteArray, s: IntArray): Boolean {
        var clean = true
        for (i in 0 until nsym) {
            var v = 0
            for (b in cw) v = (if (v == 0) 0 else EXP[LOG[v] + i]) xor (b.toInt() and 255)
            s[i] = v
            if (v != 0) clean = false
        }
        return clean
    }

    /** Corrects cw in place. Returns false when there are too many errors. */
    fun decode(cw: ByteArray): Boolean {
        val s = IntArray(nsym)
        if (syndromes(cw, s)) return true
        // Berlekamp-Massey; polynomials are stored lowest degree first.
        var c = IntArray(nsym + 1).also { it[0] = 1 }
        var b = IntArray(nsym + 1).also { it[0] = 1 }
        var l = 0
        var m = 1
        var bb = 1
        for (n in 0 until nsym) {
            var d = s[n]
            for (i in 1..l) d = d xor mul(c[i], s[n - i])
            if (d == 0) {
                m++
                continue
            }
            val t = c.copyOf()
            val coef = mul(d, inv(bb))
            for (i in 0..nsym - m) c[i + m] = c[i + m] xor mul(coef, b[i])
            if (2 * l <= n) {
                l = n + 1 - l
                b = t
                bb = d
                m = 1
            } else m++
        }
        if (l * 2 > nsym) return false
        // Error evaluator: S(x) * C(x) mod x^nsym
        val omega = IntArray(nsym)
        for (i in 0 until nsym) for (j in 0..minOf(i, l)) omega[i] = omega[i] xor mul(c[j], s[i - j])
        var found = 0
        for (pos in 0 until 255) {
            val power = 254 - pos
            val xInv = EXP[(255 - power) % 255]
            if (eval(c, xInv) != 0) continue
            var deriv = 0
            var xp = 1
            val x2 = mul(xInv, xInv)
            var i = 1
            while (i <= nsym) {
                deriv = deriv xor mul(c[i], xp)
                xp = mul(xp, x2)
                i += 2
            }
            if (deriv == 0) return false
            val mag = mul(EXP[power % 255], mul(eval(omega, xInv), inv(deriv)))
            cw[pos] = (cw[pos].toInt() xor mag).toByte()
            found++
        }
        return found == l && syndromes(cw, s)
    }

    private fun eval(p: IntArray, x: Int): Int {
        var v = 0
        for (i in p.indices.reversed()) v = mul(v, x) xor p[i]
        return v
    }

    companion object {
        private val EXP = IntArray(512)
        private val LOG = IntArray(256)

        init {
            var x = 1
            for (i in 0 until 255) {
                EXP[i] = x
                LOG[x] = i
                x = x shl 1
                if (x and 256 != 0) x = x xor 0x11d
            }
            for (i in 255 until 512) EXP[i] = EXP[i - 255]
        }

        private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
        private fun inv(a: Int) = EXP[255 - LOG[a]]
    }
}
