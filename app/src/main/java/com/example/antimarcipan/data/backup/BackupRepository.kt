package com.example.antimarcipan.data.backup

import com.example.antimarcipan.i18n.tr

import android.content.Context
import android.net.Uri
import com.example.antimarcipan.data.local.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Ruční záloha a obnova dat (sbírka + balíky) do/z jednoho souboru.
 * Doplněk k automatické cloudové záloze — zaručená pojistka proti ztrátě
 * dat při odinstalaci nebo přenosu do jiného telefonu.
 */
class BackupRepository(
    private val context: Context,
    private val db: AppDatabase,
) {
    private val dbName = "mtg-scanner.db"

    /**
     * Záloha = ZIP: databáze + obrázky karet (card_images/). Po obnově se tak obrázky
     * nemusí znovu stahovat.
     */
    suspend fun exportTo(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // Sloučí WAL do hlavního souboru, ať je záloha kompletní.
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
            val dbFile = context.getDatabasePath(dbName)
            val imgDir = java.io.File(context.filesDir, "card_images")
            context.contentResolver.openOutputStream(uri)?.use { raw ->
                java.util.zip.ZipOutputStream(raw.buffered()).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("db/$dbName"))
                    dbFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    imgDir.listFiles()?.forEach { f ->
                        if (!f.isFile) return@forEach
                        // JPEG už je komprimovaný — uložit bez další komprese (rychlejší).
                        val e = java.util.zip.ZipEntry("card_images/${f.name}").apply {
                            method = java.util.zip.ZipEntry.STORED
                            size = f.length(); compressedSize = f.length()
                            crc = java.util.zip.CRC32().also { c -> f.inputStream().use { i -> val b = ByteArray(8192); while (true) { val n = i.read(b); if (n < 0) break; c.update(b, 0, n) } } }.value
                        }
                        zip.putNextEntry(e)
                        f.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            } ?: error(tr("Nepodařilo se otevřít cílový soubor."))
            Unit
        }
    }

    /**
     * Obnoví data ze zálohy (ZIP s obrázky, nebo starší holá databáze .db).
     * Po obnově je potřeba aplikaci restartovat.
     */
    suspend fun importFrom(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val head = context.contentResolver.openInputStream(uri)?.use { i -> ByteArray(2).also { i.read(it) } }
                ?: error(tr("Nepodařilo se otevřít zálohu."))
            val isZip = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
            db.close()
            val dbFile = context.getDatabasePath(dbName)
            context.getDatabasePath("$dbName-wal").delete()
            context.getDatabasePath("$dbName-shm").delete()
            val imgDir = java.io.File(context.filesDir, "card_images").apply { mkdirs() }
            context.contentResolver.openInputStream(uri)?.use { raw ->
                if (!isZip) { dbFile.outputStream().use { raw.copyTo(it) }; return@use }
                java.util.zip.ZipInputStream(raw.buffered()).use { zip ->
                    while (true) {
                        val e = zip.nextEntry ?: break
                        val name = e.name
                        when {
                            name == "db/$dbName" -> dbFile.outputStream().use { zip.copyTo(it) }
                            name.startsWith("card_images/") && !name.contains("..") && !e.isDirectory ->
                                java.io.File(imgDir, name.substringAfter("card_images/")).outputStream().use { zip.copyTo(it) }
                        }
                        zip.closeEntry()
                    }
                }
            } ?: error(tr("Nepodařilo se otevřít zálohu."))
            Unit
        }
    }

    fun suggestedFileName(): String {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
            .format(java.util.Date())
        return "grimoar-zaloha-$ts.zip"
    }
}
