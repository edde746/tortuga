package com.edde746.tortuga.app

import kotlinx.coroutines.CoroutineExceptionHandler
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the coroutines of an app's scope threw, for a test that runs whole apps in real time: the product ends on it
 * (a scope without [handler] would only print it), so the test fails on it with [check], before its teardown closes
 * what they still use. It is printed too, for a test that fails before its [check].
 */
internal class ScopeFailures {
    private val thrown = CopyOnWriteArrayList<Throwable>()

    val handler = CoroutineExceptionHandler { _, e ->
        e.printStackTrace()
        thrown += e
    }

    fun check() {
        val first = thrown.firstOrNull() ?: return
        throw AssertionError("a coroutine of the app threw", first).apply { thrown.drop(1).forEach(::addSuppressed) }
    }
}
