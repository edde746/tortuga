package com.edde746.tortuga.desktop.secrets

import com.edde746.tortuga.secrets.SecretStore
import com.edde746.tortuga.secrets.SecretStoreContract

/**
 * The contract against this OS's protected store: Windows Credential Manager, or libsecret, never the file
 * [LinuxSecretStore] falls back to (`:app-desktop:secretStoreTest`).
 */
class DesktopSecretStoreTest : SecretStoreContract() {
    override fun createStore(): SecretStore =
        if (System.getProperty("os.name").startsWith("Windows")) WindowsCredentialStore() else LibsecretStore()
}
