package com.edde746.tortuga.desktop.secrets

import com.edde746.tortuga.desktop.PlatformLog
import com.edde746.tortuga.secrets.SecretStore
import dev.edde746.desktop.secrets.LibsecretStore
import dev.edde746.desktop.secrets.LinuxSecretStore
import dev.edde746.desktop.secrets.SecretStore as PlatformSecretStore
import dev.edde746.desktop.secrets.WindowsCredentialStore
import java.nio.file.Path

/**
 * The [SecretStore] of the OS the app runs on: Windows Credential Manager ([WindowsCredentialStore], targets
 * `com.edde746.tortuga/<key>`) or the freedesktop Secret Service through libsecret (schema
 * `com.edde746.tortuga.Secret`), else `secrets.properties` in [dataDirectory] ([LinuxSecretStore]). Nothing native is
 * loaded until the first call.
 */
internal fun desktopSecretStore(dataDirectory: Path): SecretStore {
    val os = System.getProperty("os.name")
    return when {
        os.startsWith("Windows") -> DesktopSecretStore(windowsCredentials())
        os.startsWith("Linux") -> DesktopSecretStore(LinuxSecretStore(libsecret(), dataDirectory.resolve("secrets.properties"), PlatformLog))
        else -> throw UnsupportedOperationException("No secret store for $os: the desktop app supports Windows and Linux")
    }
}

/** Tortuga's names in Credential Manager; a change would lose every stored sign-in. */
internal fun windowsCredentials() = WindowsCredentialStore(targetPrefix = "com.edde746.tortuga/", partKeyword = "Tortuga_Part")

/** Tortuga's libsecret schema and item labels; a change of the schema would lose every stored sign-in. */
internal fun libsecret() = LibsecretStore(schemaName = "com.edde746.tortuga.Secret") { key -> "Tortuga: $key" }

/** The platform library's [store] as the app's [SecretStore]: About names its [unprotectedFile]. */
internal class DesktopSecretStore(private val store: PlatformSecretStore) : SecretStore {
    override suspend fun get(key: String): ByteArray? = store.get(key)

    override suspend fun put(key: String, value: ByteArray) = store.put(key, value)

    override suspend fun delete(key: String) = store.delete(key)

    override val unprotectedFile: String? get() = store.unprotectedFile?.toString()
}
