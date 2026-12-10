package com.edde746.tortuga.net

import okhttp3.OkHttpClient

// Android's own trust store (as the app's network security config sets it) and proxy apply already.
internal actual fun OkHttpClient.Builder.useSystemTrust() = Unit
