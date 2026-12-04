package com.sproxil.verifykit.internal

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

/** Runs callbacks on the Android main thread. The handler is created on first use. */
internal class MainThreadExecutor : Executor {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun execute(command: Runnable) {
        handler.post(command)
    }
}
