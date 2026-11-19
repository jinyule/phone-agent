package android.net

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A network whose [hashCode] holds the thread that asks, as a set adding it does, until [release];
 * [entered] counts down once a thread is held. In this package for [Network]'s package-private
 * constructor. A test that holds a thread waits at most [WAIT_S] each way.
 */
internal class BlockingNetwork : Network() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    override fun hashCode(): Int {
        entered.countDown()
        check(release.await(WAIT_S, TimeUnit.SECONDS)) { "the held thread was not released" }
        return HASH
    }

    override fun equals(other: Any?): Boolean = other === this

    companion object {
        const val WAIT_S: Long = 8
        private const val HASH = 37
    }
}
