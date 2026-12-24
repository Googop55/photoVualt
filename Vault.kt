package com.vault.photos

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class Vault(c: Context) : SQLiteOpenHelper(c, "vault.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE meta(salt BLOB, chk BLOB)")
        db.execSQL("CREATE TABLE photo(id INTEGER PRIMARY KEY, mime TEXT, thumb BLOB)")
        db.execSQL("CREATE TABLE chunk(photo INTEGER, seq INTEGER, data BLOB, PRIMARY KEY(photo,seq))")
        onUpgrade(db, 1, 2)
    }
    override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) {
        db.execSQL("ALTER TABLE photo ADD COLUMN uid TEXT")
        db.execSQL("UPDATE photo SET uid=lower(hex(randomblob(16)))")
        db.execSQL("CREATE TABLE gone(uid TEXT PRIMARY KEY)")
    }

    fun exists() = readableDatabase.rawQuery("SELECT 1 FROM meta", null).use { it.moveToFirst() }

    fun derive(pass: CharArray, salt: ByteArray) = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass, salt, 600_000, 256)).encoded, "AES")

    fun create(pass: CharArray): SecretKeySpec {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = derive(pass, salt)
        writableDatabase.insertOrThrow("meta", null, ContentValues().apply {
            put("salt", salt); put("chk", seal(key, "ok".toByteArray()))
        })
        return key
    }

    fun unlock(pass: CharArray): SecretKeySpec? =
        readableDatabase.rawQuery("SELECT salt, chk FROM meta", null).use {
            it.moveToFirst()
            val key = derive(pass, it.getBlob(0))
            if (runCatching { open(key, it.getBlob(1)) }.isSuccess) key else null
        }

    // AES-256-GCM: أول 12 بايت هي IV
    fun seal(key: SecretKeySpec, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.iv + c.doFinal(plain)
    }
    fun open(key: SecretKeySpec, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }

    fun add(key: SecretKeySpec, mime: String, image: ByteArray, thumb: ByteArray) =
        insert(java.util.UUID.randomUUID().toString().replace("-", ""), mime, seal(key, thumb), seal(key, image))

    // تُقسَّم الصورة المشفرة لأن SQLite في أندرويد لا يقرأ صفاً أكبر من 2MB
    fun insert(uid: String, mime: String, thumb: ByteArray, enc: ByteArray) {
        if (uid in uids()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("photo", null, ContentValues().apply {
                put("uid", uid); put("mime", mime); put("thumb", thumb)
            })
            val size = 512 * 1024
            for (i in 0..(enc.size - 1) / size) db.insertOrThrow("chunk", null, ContentValues().apply {
                put("photo", id); put("seq", i)
                put("data", enc.copyOfRange(i * size, minOf(enc.size, (i + 1) * size)))
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun strings(sql: String) = readableDatabase.rawQuery(sql, null).use {
        buildList { while (it.moveToNext()) add(it.getString(0)) }
    }
    fun uids() = strings("SELECT uid FROM photo")
    fun gone() = strings("SELECT uid FROM gone")
    fun idOf(uid: String): Long? = readableDatabase.rawQuery("SELECT id FROM photo WHERE uid=?", arrayOf(uid))
        .use { if (it.moveToFirst()) it.getLong(0) else null }

    fun meta(): Pair<ByteArray, ByteArray> = readableDatabase.rawQuery("SELECT salt, chk FROM meta", null)
        .use { it.moveToFirst(); it.getBlob(0) to it.getBlob(1) }
    fun setMeta(salt: ByteArray, chk: ByteArray) {
        writableDatabase.update("meta", ContentValues().apply { put("salt", salt); put("chk", chk) }, null, null)
    }

    // سجل صورة واحدة مشفرة: يستعمل في النسخ الاحتياطي والمزامنة
    fun write(out: DataOutputStream, uid: String) {
        val id = idOf(uid)!!
        val thumb = readableDatabase.rawQuery("SELECT thumb FROM photo WHERE id=?", arrayOf("$id"))
            .use { it.moveToFirst(); it.getBlob(0) }
        out.writeUTF(uid); out.writeUTF(mime(id))
        for (part in listOf(thumb, raw(id))) { out.writeInt(part.size); out.write(part) }
    }
    // from = مفتاح المصدر إن اختلف عن مفتاح الخزنة الحالية
    fun read(inp: DataInputStream, key: SecretKeySpec, from: SecretKeySpec = key) {
        val uid = inp.readUTF(); val mime = inp.readUTF()
        var (thumb, enc) = List(2) { ByteArray(inp.readInt()).also { inp.readFully(it) } }
        if (from != key) { thumb = seal(key, open(from, thumb)); enc = seal(key, open(from, enc)) }
        insert(uid, mime, thumb, enc)
    }

    fun list(key: SecretKeySpec): List<Pair<Long, ByteArray>> =
        readableDatabase.rawQuery("SELECT id, thumb FROM photo ORDER BY id DESC", null).use {
            buildList { while (it.moveToNext()) add(it.getLong(0) to open(key, it.getBlob(1))) }
        }

    private fun raw(id: Long): ByteArray {
        val out = ByteArrayOutputStream()
        readableDatabase.rawQuery("SELECT data FROM chunk WHERE photo=? ORDER BY seq", arrayOf("$id")).use {
            while (it.moveToNext()) out.write(it.getBlob(0))
        }
        return out.toByteArray()
    }
    fun load(key: SecretKeySpec, id: Long) = open(key, raw(id))

    fun mime(id: Long): String = readableDatabase.rawQuery("SELECT mime FROM photo WHERE id=?", arrayOf("$id"))
        .use { it.moveToFirst(); it.getString(0) }

    fun delete(id: Long) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO gone SELECT uid FROM photo WHERE id=?", arrayOf(id))
        writableDatabase.delete("chunk", "photo=?", arrayOf("$id"))
        writableDatabase.delete("photo", "id=?", arrayOf("$id"))
    }
}
