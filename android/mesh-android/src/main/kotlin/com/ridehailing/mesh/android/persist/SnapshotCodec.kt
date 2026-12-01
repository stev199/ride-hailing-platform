package com.ridehailing.mesh.android.persist

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * M-4c (Stage 4 persistence): versioned binary snapshot codec, big-endian (the
 * protocol's convention), forward-compat by the D46 rule - an unknown VERSION is
 * not an error to crash on, it is a reason to START FRESH (the mesh re-discovers
 * routes and re-hears beacons within seconds; a corrupted or future-format
 * snapshot regenerates, never blocks startup).
 *
 * Layout v1:
 *   magic "MSH" | ver u8 = 1
 *   | seenCount u16, then per key: oLen u8 + originId, mLen u8 + msgId, expiresAt i64
 *   | routeCount u16, then per route: dLen u8 + dest utf8, cost f64, expiresAt i64,
 *     hopCount u8, then per hop: nLen u8 + node utf8, etx f64, batt f64, load f64,
 *     instab f64, latency f64, revoked u8
 *   | queueCount u16, then per item: idLen u8 + id utf8, envLen u16 + envelope bytes,
 *     hasNext u8 (+ nLen u8 + nextHop utf8 when 1), expiresAt i64, queuedAt i64
 *
 * Anti-corrupt-file DoS: counts are hard-capped; anything past the caps or any
 * read past the buffer boundary yields NULL (caller starts fresh).
 */
object SnapshotCodec {

    const val VERSION: Int = 1
    private val MAGIC = byteArrayOf('M'.code.toByte(), 'S'.code.toByte(), 'H'.code.toByte())

    /** Mirrors SeenCache.DEFAULT_CAPACITY (4096); anything larger is a corrupt file. */
    const val MAX_SEEN: Int = 4096

    /** Route tables are bounded by beacon adjacency; 256 is generous for 3-hop meshes. */
    const val MAX_ROUTES: Int = 256

    /** Store-and-forward is capped upstream; 128 persisted items is generous. */
    const val MAX_QUEUED: Int = 128

    fun encode(state: MeshPersistedState): ByteArray {
        val out = ByteArrayOutputStream()
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) { out.write((v ushr 8) and 0xFF); out.write(v and 0xFF) }
        fun i64(v: Long) { for (s in 7 downTo 0) out.write(((v ushr (8 * s)) and 0xFF).toInt()) }
        fun f64(v: Double) = i64(java.lang.Double.doubleToLongBits(v))
        fun bytes(b: ByteArray) { u16(b.size); out.write(b) }
        fun str(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            require(b.size <= 255) { "string too long" }
            u8(b.size); out.write(b)
        }

        out.write(MAGIC)
        u8(VERSION)

        require(state.seenKeys.size <= MAX_SEEN) { "seen too large" }
        u16(state.seenKeys.size)
        for (k in state.seenKeys) {
            u8(k.originId.size); out.write(k.originId)
            u8(k.msgId.size); out.write(k.msgId)
            i64(k.expiresAtMs)
        }

        require(state.routes.size <= MAX_ROUTES) { "routes too large" }
        u16(state.routes.size)
        for (r in state.routes) {
            str(r.destination)
            f64(r.cost)
            i64(r.expiresAtMs)
            u8(r.hops.size)
            for (h in r.hops) {
                str(h.node)
                f64(h.etx); f64(h.batteryPenalty); f64(h.loadPenalty); f64(h.instabilityPenalty)
                f64(h.latencyMs)
                u8(if (h.revoked) 1 else 0)
            }
        }

        require(state.queued.size <= MAX_QUEUED) { "queue too large" }
        u16(state.queued.size)
        for (q in state.queued) {
            str(q.id)
            bytes(q.envelopeBytes)
            if (q.nextHop == null) u8(0) else { u8(1); str(q.nextHop) }
            i64(q.expiresAtMs)
            i64(q.queuedAtMs)
        }
        return out.toByteArray()
    }

    /** NULL on ANY malformation (magic/version/bounds/truncation) - start fresh. */
    fun decode(data: ByteArray?): MeshPersistedState? {
        if (data == null || data.size < 4) return null
        val buf = ByteBuffer.wrap(data)
        val magic = ByteArray(3)
        buf.get(magic)
        if (!magic.contentEquals(MAGIC)) return null
        val ver = buf.get().toInt() and 0xFF
        if (ver != VERSION) return null

        fun u8(): Int {
            if (buf.remaining() < 1) throw IndexOutOfBoundsException()
            return buf.get().toInt() and 0xFF
        }
        fun u16(): Int {
            if (buf.remaining() < 2) throw IndexOutOfBoundsException()
            return ((buf.get().toInt() and 0xFF) shl 8) or (buf.get().toInt() and 0xFF)
        }
        fun i64(): Long {
            if (buf.remaining() < 8) throw IndexOutOfBoundsException()
            return buf.long
        }
        fun f64(): Double = java.lang.Double.longBitsToDouble(i64())
        fun bytes(maxLen: Int): ByteArray {
            val len = u16()
            if (len > maxLen || buf.remaining() < len) throw IndexOutOfBoundsException()
            val b = ByteArray(len); buf.get(b); return b
        }
        fun str(): String {
            val len = u8()
            if (buf.remaining() < len) throw IndexOutOfBoundsException()
            val b = ByteArray(len); buf.get(b); return String(b, Charsets.UTF_8)
        }

        return try {
            val seenCount = u16()
            if (seenCount > MAX_SEEN) return null
            val seen = ArrayList<PersistedSeenKey>(seenCount)
            repeat(seenCount) {
                val oLen = u8(); if (buf.remaining() < oLen) throw IndexOutOfBoundsException()
                val origin = ByteArray(oLen); buf.get(origin)
                val mLen = u8(); if (buf.remaining() < mLen) throw IndexOutOfBoundsException()
                val msg = ByteArray(mLen); buf.get(msg)
                seen += PersistedSeenKey(origin, msg, i64())
            }

            val routeCount = u16()
            if (routeCount > MAX_ROUTES) return null
            val routes = ArrayList<PersistedRoute>(routeCount)
            repeat(routeCount) {
                val dest = str()
                val cost = f64()
                val expires = i64()
                val hopCount = u8()
                val hops = ArrayList<PersistedHop>(hopCount)
                repeat(hopCount) {
                    val node = str()
                    val etx = f64(); val batt = f64(); val load = f64(); val instab = f64(); val lat = f64()
                    val revoked = u8() == 1
                    hops += PersistedHop(node, etx, batt, load, instab, lat, revoked)
                }
                routes += PersistedRoute(dest, cost, expires, hops)
            }

            val queueCount = u16()
            if (queueCount > MAX_QUEUED) return null
            val queue = ArrayList<PersistedQueued>(queueCount)
            repeat(queueCount) {
                val id = str()
                val env = bytes(4096)
                val has = u8()
                val next = if (has == 1) str() else null
                queue += PersistedQueued(id, env, next, i64(), i64())
            }
            if (buf.hasRemaining()) return null // trailing garbage -> not our format
            MeshPersistedState(seen, routes, queue)
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
