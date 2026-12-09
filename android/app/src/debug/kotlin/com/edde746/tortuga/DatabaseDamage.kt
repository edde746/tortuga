package com.edde746.tortuga

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * The test builds' damaged database, for the startup failure harness: `am broadcast -n
 * com.edde746.tortuga.dev/com.edde746.tortuga.DatabaseDamage --ez damage true` (the shell holds DUMP, which guards it)
 * overwrites the first 8 KiB of the product's database, its header and first pages, with random bytes and deletes its
 * write-ahead log, as a failing disk or an interrupted copy leaves a database; send it while the app is stopped, so
 * nothing has the database open. Every broadcast answers (its result data) with the databases folder: a line per file,
 * its name, size and first 32 bytes in hex.
 */
class DatabaseDamage : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val database = context.getDatabasePath("tortuga.db")
        if (intent.getBooleanExtra("damage", false)) {
            check(database.isFile) { "There is no database to damage" }
            File("${database.path}-wal").delete()
            File("${database.path}-shm").delete()
            RandomAccessFile(database, "rw").use { it.write(Random.nextBytes(8192)) }
        }
        resultData = database.parentFile?.listFiles().orEmpty().sortedBy { it.name }.joinToString(";") { file ->
            val bytes = ByteArray(32)
            val read = file.inputStream().use { it.read(bytes) }.coerceAtLeast(0)
            val head = bytes.take(read).joinToString("") { "%02x".format(it) }
            "${file.name} ${file.length()} $head"
        }
    }
}
