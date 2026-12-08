package com.example.safestreamchat.security

import android.os.SystemClock
import java.security.SecureRandom
import java.util.ArrayDeque

class ChatFloodGuard {

    private val sessionSalt: Long = SecureRandom().nextLong()
    private val fnvOffsetBasis = -3750763034362895579L
    private val fnvPrime = 1099511628211L
    private val globalTimestamps = ArrayDeque<Long>(MAX_GLOBAL_PER_SEC)

    private val userLastSeen = object : LinkedHashMap<Long, Long>(128, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean {
            return size > 128
        }
    }

    private val recentTextHashes = object : LinkedHashMap<Long, Long>(128, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean {
            return size > 128
        }
    }

    private val lock = Any()

    companion object {
        private const val MAX_GLOBAL_PER_SEC = 25
        private const val WINDOW_MS = 1000L
        private const val USER_COOLDOWN_MS = 800L
        private const val DUPLICATE_COOLDOWN_MS = 3500L
    }

    private fun saltedHash64(input: String): Long {
        var hash = fnvOffsetBasis xor sessionSalt
        for (i in input.indices) {
            hash = hash xor input[i].lowercaseChar().code.toLong()
            hash *= fnvPrime
        }
        return hash
    }

    fun allowMessage(author: String, text: String, isSystem: Boolean = false, bypassCooldown: Boolean = false): Boolean {
        if (isSystem) return true

        val now = SystemClock.elapsedRealtime()
        val authorHash = saltedHash64(author)
        val textHash = saltedHash64(text)

        synchronized(lock) {
            while (globalTimestamps.isNotEmpty() && now - globalTimestamps.first() > WINDOW_MS) {
                globalTimestamps.removeFirst()
            }
            if (globalTimestamps.size >= MAX_GLOBAL_PER_SEC) {
                return false
            }

            if (!bypassCooldown) {
                val lastUserTime = userLastSeen[authorHash]
                if (lastUserTime != null && now - lastUserTime < USER_COOLDOWN_MS) {
                    return false
                }
            }

            val lastTextTime = recentTextHashes[textHash]
            if (lastTextTime != null && now - lastTextTime < DUPLICATE_COOLDOWN_MS) {
                return false
            }

            globalTimestamps.addLast(now)
            userLastSeen[authorHash] = now
            recentTextHashes[textHash] = now
            return true
        }
    }

    fun reset() {
        synchronized(lock) {
            globalTimestamps.clear()
            userLastSeen.clear()
            recentTextHashes.clear()
        }
    }
}