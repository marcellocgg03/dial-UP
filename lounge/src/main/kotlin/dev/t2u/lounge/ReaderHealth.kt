package dev.t2u.lounge

// The death accounting of the RPC reader: what to do after each stream the reader read.

import java.util.concurrent.atomic.AtomicInteger

/** What the RPC loop does after a stream: reopen it, hand over to a token refresh, or end the session. */
internal enum class ReaderVerdict {
    REOPEN,
    REFRESH,
    GIVE_UP_STARTING,
    GIVE_UP,
}

/** Counts the readers that die at once and says what the loop does next (see [RpcLongPoll]). */
internal class ReaderHealth {
    /** Consecutive quick reader deaths, across readers (a refresh starts a new reader); reset by a healthy or normally ended stream. */
    private val quickDeaths = AtomicInteger(0)

    /** True once the cap handed over to a token refresh and no healthy stream has been read since. */
    @Volatile
    private var refreshedForDeaths = false

    /**
     * The verdict after a stream that lived [livedMs]; [died] says the reader threw. Only a death below [MIN_STREAM_MS]
     * counts. At [MAX_QUICK_READER_DEATHS] [starting] is asked first (there is no refresh to take while the session
     * starts), then whether the refresh was already taken. A longer-lived stream, or one that ended without a death, resets.
     */
    fun afterStream(died: Boolean, livedMs: Long, starting: () -> Boolean): ReaderVerdict {
        if (died && livedMs < MIN_STREAM_MS) {
            if (quickDeaths.incrementAndGet() >= MAX_QUICK_READER_DEATHS) {
                if (starting()) return ReaderVerdict.GIVE_UP_STARTING
                if (refreshedForDeaths) return ReaderVerdict.GIVE_UP
                refreshedForDeaths = true
                quickDeaths.set(0)
                return ReaderVerdict.REFRESH
            }
        } else {
            quickDeaths.set(0)
            refreshedForDeaths = false
        }
        return ReaderVerdict.REOPEN
    }
}
