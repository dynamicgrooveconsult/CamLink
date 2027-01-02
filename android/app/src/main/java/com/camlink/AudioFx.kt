package com.camlink

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Voice presets applied to the microphone sound (stream, recording and headphone monitor all hear it).
 * 0 = Natural: nothing touches the sound. Runs on 48 kHz stereo 16-bit little-endian blocks, in place.
 */
object AudioFx {
    val names = listOf(
        "Natural (original sound)",
        "Clean voice (cuts room echo)",
        "Studio voice",
        "Radio / broadcast",
        "Church hall (reverb)",
        "Echo",
        "Telephone"
    )
    val notes = listOf(
        "Nothing is added or removed. Best with a lapel mic.",
        "Removes room echo and reverb tails, and quiets the room between words. Slide the amount up for a stronger effect. A mic close to the mouth always helps most.",
        "Warm, clear, even voice: low rumble cut, a little presence, gentle levelling.",
        "Strong, punchy, close voice like a radio presenter.",
        "Adds the sound of a big hall. The slider sets how much.",
        "Repeating echo. The slider sets how loud the repeats are.",
        "Narrow, small-speaker sound like a phone call."
    )

    @Volatile var preset = 0
    @Volatile var amount = 0.5f                       // 0..1

    private const val FS = 48000f
    private var built = -1

    private class Bq {
        var b0 = 1f; var b1 = 0f; var b2 = 0f; var a1 = 0f; var a2 = 0f
        var z1 = 0f; var z2 = 0f
        fun p(x: Float): Float { val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y }
        fun set(nb0: Float, nb1: Float, nb2: Float, a0: Float, na1: Float, na2: Float): Bq {
            b0 = nb0 / a0; b1 = nb1 / a0; b2 = nb2 / a0; a1 = na1 / a0; a2 = na2 / a0; return this
        }
        fun reset() { z1 = 0f; z2 = 0f }
    }

    private fun hp(f: Float, q: Float = 0.707f): Bq { val w = 2 * PI.toFloat() * f / FS; val c = cos(w); val al = sin(w) / (2 * q)
        return Bq().set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al) }
    private fun lp(f: Float, q: Float = 0.707f): Bq { val w = 2 * PI.toFloat() * f / FS; val c = cos(w); val al = sin(w) / (2 * q)
        return Bq().set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al) }
    private fun peak(f: Float, q: Float, db: Float): Bq { val a = 10f.pow(db / 40); val w = 2 * PI.toFloat() * f / FS; val c = cos(w); val al = sin(w) / (2 * q)
        return Bq().set(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a) }
    private fun lowShelf(f: Float, db: Float): Bq { val a = 10f.pow(db / 40); val w = 2 * PI.toFloat() * f / FS; val c = cos(w); val s = sin(w)
        val be = 2 * sqrt(a) * (s / 2 * sqrt(2f))
        return Bq().set(a * ((a + 1) - (a - 1) * c + be), 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - be),
            (a + 1) + (a - 1) * c + be, -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - be) }
    private fun highShelf(f: Float, db: Float): Bq { val a = 10f.pow(db / 40); val w = 2 * PI.toFloat() * f / FS; val c = cos(w); val s = sin(w)
        val be = 2 * sqrt(a) * (s / 2 * sqrt(2f))
        return Bq().set(a * ((a + 1) + (a - 1) * c + be), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - be),
            (a + 1) - (a - 1) * c + be, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - be) }

    /** Room-echo remover: estimates the late reflections of each sound from what was heard about 50 ms earlier and takes them out of the spectrum. */
    private class Derev {
        val F = 512; val H = 128; val K = 257; val M = 19; val R = 24
        val win = FloatArray(F) { sqrt(0.5f * (1f - cos(2f * PI.toFloat() * it / F))) }
        val cosT = FloatArray(F / 2) { cos(2f * PI.toFloat() * it / F) }
        val sinT = FloatArray(F / 2) { -sin(2f * PI.toFloat() * it / F) }
        val rev = IntArray(F).also { a -> var bits = 0; while ((1 shl bits) < F) bits++
            for (i in 0 until F) { var x = i; var y = 0; for (b in 0 until bits) { y = (y shl 1) or (x and 1); x = x shr 1 }; a[i] = y } }
        val re = FloatArray(F); val im = FloatArray(F)
        val ring = FloatArray(F); var rp = 0; var fill = 0
        val hist = Array(R) { FloatArray(K) }; var ht = 0
        val ps = FloatArray(K); val gs = FloatArray(K) { 1f }; val gt = FloatArray(K)
        val ola = FloatArray(F)
        val outQ = FloatArray(4096); var qh = 0; var qt = 0; var qn = 0
        init { repeat(H) { outQ[qt] = 0f; qt = (qt + 1) and 4095; qn++ } }

        fun fft(a: FloatArray, b: FloatArray) {
            for (i in 0 until F) { val j = rev[i]; if (j > i) { val t = a[i]; a[i] = a[j]; a[j] = t; val u = b[i]; b[i] = b[j]; b[j] = u } }
            var len = 2
            while (len <= F) {
                val half = len / 2; val step = F / len
                var i = 0
                while (i < F) {
                    var k = 0
                    for (j in i until i + half) {
                        val wr = cosT[k]; val wi = sinT[k]
                        val xr = a[j + half] * wr - b[j + half] * wi; val xi = a[j + half] * wi + b[j + half] * wr
                        a[j + half] = a[j] - xr; b[j + half] = b[j] - xi; a[j] += xr; b[j] += xi
                        k += step
                    }
                    i += len
                }
                len = len shl 1
            }
        }

        private fun frame(strength: Float) {
            for (i in 0 until F) { re[i] = ring[(rp + i) % F] * win[i]; im[i] = 0f }
            fft(re, im)
            val t60 = 0.4f + 0.8f * strength
            val alpha = Math.exp((-13.8 * (M * H / FS) / t60).toDouble()).toFloat()
            val beta = minOf(1f + 1.6f * strength, 0.7f / alpha)
            val cur = hist[ht % R]
            val old = hist[((ht - M) % R + R) % R]
            for (k in 0 until K) {
                val pw = re[k] * re[k] + im[k] * im[k]
                ps[k] = 0.6f * ps[k] + 0.4f * pw
                cur[k] = ps[k]
                val late = alpha * old[k]
                val g2 = if (ps[k] > 1e-11f) maxOf(0.0225f, 1f - beta * late / ps[k]) else 1f
                gt[k] = sqrt(g2)
            }
            for (k in 0 until K) {
                val a = gt[if (k > 0) k - 1 else 0]; val b = gt[k]; val c = gt[if (k < K - 1) k + 1 else K - 1]
                val g = 0.25f * a + 0.5f * b + 0.25f * c
                gs[k] += (g - gs[k]) * (if (g < gs[k]) 0.7f else 0.3f)
            }
            for (k in 0 until K) { re[k] *= gs[k]; im[k] *= gs[k]; if (k in 1 until F / 2) { re[F - k] = re[k]; im[F - k] = -im[k] } }
            for (i in 0 until F) im[i] = -im[i]
            fft(re, im)
            for (i in 0 until F) ola[i] += re[i] / F * win[i] * 0.5f
            for (i in 0 until H) { outQ[qt] = ola[i]; qt = (qt + 1) and 4095; qn++ }
            System.arraycopy(ola, H, ola, 0, F - H); java.util.Arrays.fill(ola, F - H, F, 0f)
            ht++
        }

        fun p(x: Float, strength: Float): Float {
            ring[rp] = x; rp = (rp + 1) % F; fill++
            if (fill >= H) { fill = 0; frame(strength) }
            val o = if (qn > 0) outQ[qh] else 0f
            if (qn > 0) { qh = (qh + 1) and 4095; qn-- }
            return o
        }
    }
    private var dr = Derev()
    /** Delay that the chosen preset adds to the sound, so the audio can be stamped earlier by the same amount. */
    fun latencyUs(): Long = if (preset == 1) 10_700L else 0L

    private var fl: List<Bq> = emptyList()
    private var fr: List<Bq> = emptyList()

    // dynamics state
    private var ref = 0.05f; private var env = 0f; private var hold = 0; private var xg = 1f
    private var cEnv = 0f; private var cg = 1f

    // reverb: 4 combs + 2 all-pass per side
    private class Comb(val n: Int) { val buf = FloatArray(n); var i = 0; var lpv = 0f
        fun p(x: Float, fb: Float, damp: Float): Float { val o = buf[i]; lpv = o * (1 - damp) + lpv * damp; buf[i] = x + lpv * fb; if (++i >= n) i = 0; return o } }
    private class Ap(val n: Int) { val buf = FloatArray(n); var i = 0
        fun p(x: Float): Float { val b = buf[i]; val o = -x + b; buf[i] = x + b * 0.5f; if (++i >= n) i = 0; return o } }
    private var cl: Array<Comb> = emptyArray(); private var cr: Array<Comb> = emptyArray()
    private var al: Array<Ap> = emptyArray(); private var ar: Array<Ap> = emptyArray()

    // echo
    private val dl = 15360                               // 320 ms
    private var eL = FloatArray(dl); private var eR = FloatArray(dl); private var ei = 0

    private fun build(p: Int) {
        built = p
        when (p) {
            1 -> { fl = listOf(hp(100f), peak(260f, 0.9f, -2.5f), peak(3500f, 0.8f, 2f)); fr = listOf(hp(100f), peak(260f, 0.9f, -2.5f), peak(3500f, 0.8f, 2f)) }
            2 -> { fl = listOf(hp(80f), lowShelf(160f, 2.5f), peak(3500f, 0.8f, 3f), highShelf(10000f, 2f)); fr = listOf(hp(80f), lowShelf(160f, 2.5f), peak(3500f, 0.8f, 3f), highShelf(10000f, 2f)) }
            3 -> { fl = listOf(hp(120f), lowShelf(200f, 3.5f), peak(3000f, 0.8f, 3f), lp(9000f)); fr = listOf(hp(120f), lowShelf(200f, 3.5f), peak(3000f, 0.8f, 3f), lp(9000f)) }
            6 -> { fl = listOf(hp(400f, 0.9f), hp(400f, 0.9f), lp(3400f, 0.9f), lp(3400f, 0.9f)); fr = listOf(hp(400f, 0.9f), hp(400f, 0.9f), lp(3400f, 0.9f), lp(3400f, 0.9f)) }
            else -> { fl = emptyList(); fr = emptyList() }
        }
        ref = 0.05f; env = 0f; hold = 0; xg = 1f; cEnv = 0f; cg = 1f
        if (p == 1) dr = Derev()
        if (p == 4) {
            cl = arrayOf(Comb(1214), Comb(1293), Comb(1390), Comb(1476)); cr = arrayOf(Comb(1237), Comb(1316), Comb(1413), Comb(1499))
            al = arrayOf(Ap(605), Ap(480)); ar = arrayOf(Ap(628), Ap(503))
        }
        if (p == 5) { eL = FloatArray(dl); eR = FloatArray(dl); ei = 0 }
    }

    fun process(b: ByteArray, n: Int) {
        val p = preset
        if (p == 0) { if (built != 0) built = 0; return }
        if (p != built) build(p)
        val amt = amount.coerceIn(0f, 1f)
        val strength = 0.35f + 0.65f * amt
        val frames = n / 4
        // dynamics settings per preset
        val useGate = p == 1
        val gateFloor = 10f.pow(-(4f + 10f * amt) / 20f)
        val useComp = p == 1 || p == 2 || p == 3
        val compThr = if (p == 3) 0.06f else 0.1f
        val compRatio = when (p) { 1 -> 2.0f; 2 -> 2f + 2f * amt; else -> 3f + 2f * amt }
        val compPow = 1f - 1f / compRatio
        val makeup = when (p) { 1 -> 1.6f; 2 -> 1.5f; else -> 1.8f }
        val wetMix = amt * 0.45f
        val echoMix = amt * 0.55f
        var o = 0
        for (k in 0 until frames) {
            var l = ((b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)).toFloat() / 32768f
            var r = ((b[o + 2].toInt() and 0xFF) or (b[o + 3].toInt() shl 8)).toFloat() / 32768f
            for (f in fl) l = f.p(l)
            for (f in fr) r = f.p(r)
            if (p == 1) { val m = dr.p((l + r) * 0.5f, strength); l = m; r = m }
            val a = max(if (l < 0) -l else l, if (r < 0) -r else r)
            if (useGate) {
                env = if (a > env) a else env * 0.9996f
                ref = if (a > ref) a else max(ref * 0.99997f, 0.004f)
                val thr = ref * 0.14f
                val target: Float
                if (env >= thr) { hold = 2900; target = 1f }
                else if (hold > 0) { hold--; target = 1f }
                else target = max(gateFloor, (env / thr).pow(1.5f))
                xg += (target - xg) * (if (target < xg) 0.0018f else 0.02f)
                l *= xg; r *= xg
            }
            if (useComp) {
                cEnv = if (a > cEnv) cEnv + (a - cEnv) * 0.004f else cEnv + (a - cEnv) * 0.0003f
                val t = if (cEnv > compThr) (compThr / cEnv).pow(compPow) else 1f
                cg += (t - cg) * (if (t < cg) 0.01f else 0.0008f)
                l *= cg * makeup; r *= cg * makeup
            }
            if (p == 4) {
                val inp = (l + r) * 0.015f
                var wl = 0f; var wr = 0f
                for (c in cl) wl += c.p(inp, 0.86f, 0.35f)
                for (c in cr) wr += c.p(inp, 0.86f, 0.35f)
                for (x in al) wl = x.p(wl)
                for (x in ar) wr = x.p(wr)
                l += wl * wetMix * 6f; r += wr * wetMix * 6f
            } else if (p == 5) {
                val dlL = eL[ei]; val dlR = eR[ei]
                eL[ei] = l + dlL * 0.38f; eR[ei] = r + dlR * 0.38f
                if (++ei >= dl) ei = 0
                l += dlL * echoMix * 1.4f; r += dlR * echoMix * 1.4f
            } else if (p == 6) { l *= 1.5f; r *= 1.5f }
            val yl = (l * 32768f).toInt().coerceIn(-32768, 32767)
            val yr = (r * 32768f).toInt().coerceIn(-32768, 32767)
            b[o] = (yl and 0xFF).toByte(); b[o + 1] = ((yl shr 8) and 0xFF).toByte()
            b[o + 2] = (yr and 0xFF).toByte(); b[o + 3] = ((yr shr 8) and 0xFF).toByte()
            o += 4
        }
    }
}
