package dev.mico

import android.content.Context
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom

/** Pairing token: random, generated once, persisted in app-private storage. */
object Token {
    private const val PREFS = "mico"
    private const val KEY = "token"
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

    fun get(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it }
        val rnd = SecureRandom()
        val t = (1..12).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
        prefs.edit().putString(KEY, t).apply()
        return t
    }

    /** Constant-time comparison. */
    fun matches(expected: String, given: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
}

object Net {
    /** Private LAN ranges, link-local, and Tailscale (100.64/10, fd7a:115c:a1e0::/48 within fc00::/7). */
    fun isPrivateOrTailscale(a: InetAddress): Boolean {
        if (a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress) return true
        val b = a.address
        return when (a) {
            is Inet4Address -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
            is Inet6Address -> (b[0].toInt() and 0xfe) == 0xfc
            else -> false
        }
    }

    fun isTailscale(a: InetAddress): Boolean {
        val b = a.address
        return a is Inet4Address && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
    }

    /** IPv4 addresses the PC can use, labelled "LAN" or "Tailscale". */
    fun addresses(): List<Pair<String, String>> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { isPrivateOrTailscale(it) }
            .map { (if (isTailscale(it)) "Tailscale" else "LAN") to it.hostAddress!! }
    } catch (e: Exception) {
        emptyList()
    }
}
