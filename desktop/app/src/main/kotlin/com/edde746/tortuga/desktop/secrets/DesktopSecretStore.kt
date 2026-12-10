package com.edde746.tortuga.desktop.secrets

import com.edde746.tortuga.secrets.SecretStore
import java.nio.file.Path

/**
 * The [SecretStore] of the OS the app runs on: Windows Credential Manager ([WindowsCredentialStore]) or the freedesktop
 * Secret Service through libsecret, else `secrets.properties` in [dataDirectory] ([LinuxSecretStore]). Nothing native
 * is loaded until the first call.
 */
internal fun desktopSecretStore(dataDirectory: Path): SecretStore {
    val os = System.getProperty("os.name")
    return when {
        os.startsWith("Windows") -> WindowsCredentialStore()
        os.startsWith("Linux") -> LinuxSecretStore(LibsecretStore(), SecretFile(dataDirectory.resolve("secrets.properties")))
        else -> throw UnsupportedOperationException("No secret store for $os: the desktop app supports Windows and Linux")
    }
}
