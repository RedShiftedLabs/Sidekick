package com.genymobile.scrcpy.companion.engine.localadb

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure-Kotlin BoringSSL-compatible SPAKE2 over Ed25519 for Android Wireless Debugging pairing.
 */
class Spake2Ed25519(
    private val myName: ByteArray = "adb pair client".toByteArray(Charsets.UTF_8),
    private val theirName: ByteArray = "adb pair server".toByteArray(Charsets.UTF_8),
    password: ByteArray,
) {
    private val wBytes: ByteArray
    private val wScalar: BigInteger
    private val xScalar: BigInteger
    private val myMsg: ByteArray

    init {
        val pwHash = MessageDigest.getInstance("SHA-512").digest(password)
        wScalar = decodeLittleEndian(pwHash).mod(L)
        wBytes = encodeLittleEndian32(wScalar)

        val rand = ByteArray(64).also { SecureRandom().nextBytes(it) }
        val xReduced = decodeLittleEndian(rand).mod(L)
        // Clear cofactor (x = 8 * xReduced mod L), matching BoringSSL SPAKE2_generate_msg.
        xScalar = xReduced.shiftLeft(3).mod(L)

        val mPoint = decompressPoint(KM_BYTES)
        val xG = scalarMult(BASE_G, xScalar)
        val wM = scalarMult(mPoint, wScalar)
        myMsg = compressPoint(pointAdd(xG, wM))
    }

    fun generateMessage(): ByteArray = myMsg.copyOf()

    fun processMessage(theirMsg: ByteArray): ByteArray {
        require(theirMsg.size == 32) { "Invalid SPAKE2 message length: ${theirMsg.size}" }
        val theirPoint = decompressPoint(theirMsg)
        val nPoint = decompressPoint(KN_BYTES)
        val wN = scalarMult(nPoint, wScalar)
        val negWN = ExtPoint(P.subtract(wN.x).mod(P), wN.y, wN.z, P.subtract(wN.t).mod(P))
        val diff = pointAdd(theirPoint, negWN)
        val kPoint = scalarMult(diff, xScalar)
        val kBytes = compressPoint(kPoint)

        val transcript = ByteArrayOutputStream()
        fun writeLenBytes(b: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(b.size.toLong()).array()
            transcript.write(lenBuf)
            transcript.write(b)
        }
        writeLenBytes(myName)
        writeLenBytes(theirName)
        writeLenBytes(myMsg)
        writeLenBytes(theirMsg)
        writeLenBytes(kBytes)
        writeLenBytes(wBytes)

        return MessageDigest.getInstance("SHA-512").digest(transcript.toByteArray())
    }

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    companion object {
        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)
        private val TWO = BigInteger.valueOf(2)
        private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        private val BASE_G: ExtPoint by lazy {
            val gy = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val gx = recoverX(gy, 0)
            ExtPoint(gx, gy, BigInteger.ONE, gx.multiply(gy).mod(P))
        }

        private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        // BoringSSL crypto/curve25519/spake25519.cc kM and kN compressed Ed25519 points
        private val KM_BYTES = hexToBytes("7918db3a1b310d006c22627570d8965999447971a6768128b265e84714c63906")
        private val KN_BYTES = hexToBytes("201bc5b343177110441e73b3ae3fbf9ff544c8138fd101c28a1a6dea4d005d6e")

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }

        private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
            val rev = bytes.reversedArray()
            return BigInteger(1, rev)
        }

        private fun encodeLittleEndian32(v: BigInteger): ByteArray {
            val be = v.mod(P).toByteArray()
            val out = ByteArray(32)
            var dst = 0
            for (i in be.indices.reversed()) {
                if (dst >= 32) break
                out[dst++] = be[i]
            }
            return out
        }

        private fun recoverX(y: BigInteger, xSign: Int): BigInteger {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val v3 = v.pow(3).mod(P)
            val v7 = v3.multiply(v3).multiply(v).mod(P)
            val uv7 = u.multiply(v7).mod(P)
            val exp = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
            var x = u.multiply(v3).multiply(uv7.modPow(exp, P)).mod(P)
            val vx2 = v.multiply(x).multiply(x).mod(P)
            if (vx2 != u) {
                x = x.multiply(SQRT_M1).mod(P)
                require(v.multiply(x).multiply(x).mod(P) == u) { "Point not on Ed25519 curve" }
            }
            if (x.testBit(0) != (xSign != 0)) {
                x = P.subtract(x).mod(P)
            }
            return x
        }

        private fun decompressPoint(bytes: ByteArray): ExtPoint {
            require(bytes.size == 32) { "Expected 32-byte point" }
            val sign = (bytes[31].toInt() ushr 7) and 1
            val copy = bytes.copyOf()
            copy[31] = (copy[31].toInt() and 0x7f).toByte()
            val y = decodeLittleEndian(copy)
            require(y < P) { "Point y out of field range" }
            val x = recoverX(y, sign)
            return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        }

        private fun compressPoint(pt: ExtPoint): ByteArray {
            val zInv = pt.z.modInverse(P)
            val x = pt.x.multiply(zInv).mod(P)
            val y = pt.y.multiply(zInv).mod(P)
            val out = encodeLittleEndian32(y)
            if (x.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }

        private fun pointAdd(a: ExtPoint, b: ExtPoint): ExtPoint {
            val aVal = b.y.subtract(b.x).multiply(a.y.subtract(a.x)).mod(P)
            val bVal = b.y.add(b.x).multiply(a.y.add(a.x)).mod(P)
            val cVal = TWO.multiply(D).multiply(a.t).multiply(b.t).mod(P)
            val dVal = TWO.multiply(a.z).multiply(b.z).mod(P)
            val e = bVal.subtract(aVal).mod(P)
            val f = dVal.subtract(cVal).mod(P)
            val g = dVal.add(cVal).mod(P)
            val h = bVal.add(aVal).mod(P)
            return ExtPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P),
            )
        }

        private fun scalarMult(pt: ExtPoint, scalar: BigInteger): ExtPoint {
            var res = IDENTITY
            var cur = pt
            val bits = scalar.bitLength()
            for (i in 0 until bits) {
                if (scalar.testBit(i)) {
                    res = pointAdd(res, cur)
                }
                cur = pointAdd(cur, cur)
            }
            return res
        }
    }
}
