package moe.desupon.platform.net

import android.net.Network
import android.os.ParcelFileDescriptor

/** Bind a duplicate so Android never takes ownership of the descriptor passed from Go. */
internal fun Network.bindNativeSocket(fd: Int): Boolean = runCatching {
    ParcelFileDescriptor.fromFd(fd).use { bindSocket(it.fileDescriptor) }
}.isSuccess
