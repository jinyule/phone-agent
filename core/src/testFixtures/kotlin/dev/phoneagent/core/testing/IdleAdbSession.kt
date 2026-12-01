package dev.phoneagent.core.testing

import dev.phoneagent.core.adb.AdbConfig
import dev.phoneagent.core.adb.AdbSession
import dev.phoneagent.core.adb.Handshake
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket

/**
 * An open [AdbSession] that is connected to nothing, for tests of code that only holds a session or
 * closes it (where a search connected, say). adbd's banner is [banner], read as a real one is: the
 * default announces no features, a banner with `features=` gives those. A command run on it fails
 * (the exchange runs on [io]). Closing it is safe.
 */
fun idleAdbSession(
    banner: String = "device::",
    io: CoroutineDispatcher = Dispatchers.IO,
): AdbSession =
    AdbSession(
        Handshake(Socket(), ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), banner, 1, 1),
        AdbConfig(),
        io,
    )
