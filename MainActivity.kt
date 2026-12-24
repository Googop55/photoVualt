package com.vault.photos

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.crypto.spec.SecretKeySpec

class MainActivity : Activity() {
    internal lateinit var vault: Vault
    internal var key: SecretKeySpec? = null
    private var picking = false
    private var exportId = -1L
    private var dialog: AlertDialog? = null

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.setFlags(FLAG_SECURE, FLAG_SECURE) // يمنع لقطات الشاشة
        vault = Vault(applicationContext)
        lockScreen()
    }

    override fun onStop() {
        super.onStop()
        if (!picking) { key = null; dialog?.dismiss(); lockScreen() }
    }

    internal fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(40, 60, 40, 40)
    }
    internal fun button(t: String, f: (Button) -> Unit) = Button(this).apply { text = t; setOnClickListener { f(this) } }
    internal fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    internal fun <T> background(work: () -> T, done: (T) -> Unit) = Thread {
        val r = runCatching(work)
        runOnUiThread { r.onSuccess(done).onFailure { toast("حدث خطأ: ${it.message}") } }
    }.start()

    internal fun lockScreen() {
        val new = !vault.exists()
        val root = column().apply { gravity = Gravity.CENTER }
        fun field(h: String) = EditText(this).apply {
            hint = h
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val p1 = field(if (new) "كلمة سر جديدة (8 أحرف على الأقل)" else "كلمة السر")
        val p2 = field("أعد كتابة كلمة السر")
        root.addView(p1)
        if (new) root.addView(p2)
        root.addView(button(if (new) "إنشاء الخزنة" else "فتح الخزنة") { b ->
            val pass = p1.text.toString()
            if (new && (pass.length < 8 || pass != p2.text.toString())) {
                toast("كلمة السر قصيرة أو غير متطابقة")
            } else {
                b.isEnabled = false
                background({ if (new) vault.create(pass.toCharArray()) else vault.unlock(pass.toCharArray()) }) {
                    if (it == null) { toast("كلمة السر خاطئة"); b.isEnabled = true }
                    else { key = it; gallery() }
                }
            }
        })
        setContentView(root)
    }

    internal fun gallery() {
        val k = key ?: return
        background({ vault.list(k).map { it.first to BitmapFactory.decodeByteArray(it.second, 0, it.second.size) } }) { items ->
            if (key == null) return@background
            val root = column()
            root.addView(button("إضافة صور") {
                pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)
            })
            root.addView(button("نسخ احتياطي") {
                pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "photos.vault"), 3)
            })
            root.addView(button("استعادة نسخة") {
                pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 4)
            })
            root.addView(button("الحساب والمزامنة") { account() })
            root.addView(GridView(this).apply {
                numColumns = 3
                verticalSpacing = 8
                horizontalSpacing = 8
                adapter = object : BaseAdapter() {
                    override fun getCount() = items.size
                    override fun getItem(i: Int) = items[i]
                    override fun getItemId(i: Int) = items[i].first
                    override fun getView(i: Int, v: View?, p: ViewGroup) =
                        ((v as? ImageView) ?: ImageView(this@MainActivity).apply {
                            layoutParams = AbsListView.LayoutParams(-1, 320)
                            scaleType = ImageView.ScaleType.CENTER_CROP
                        }).apply { setImageBitmap(items[i].second) }
                }
                setOnItemClickListener { _, _, _, id -> show(id) }
            })
            setContentView(root)
        }
    }

    private fun decode(bytes: ByteArray, max: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
            val big = maxOf(info.size.width, info.size.height)
            if (big > max) d.setTargetSampleSize((big + max - 1) / max)
        }

    private fun show(id: Long) {
        val k = key ?: return
        background({ decode(vault.load(k, id), 2048) }) { bmp ->
            if (key == null) return@background
            val image = ImageView(this).apply { setImageBitmap(bmp); adjustViewBounds = true }
            dialog = AlertDialog.Builder(this).setView(image)
                .setPositiveButton("استخراج") { _, _ ->
                    exportId = id
                    val mime = vault.mime(id)
                    pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime).putExtra(Intent.EXTRA_TITLE, "photo_$id.${mime.substringAfter('/')}"), 2)
                }
                .setNegativeButton("حذف") { _, _ ->
                    dialog = AlertDialog.Builder(this).setMessage("حذف الصورة نهائياً؟")
                        .setPositiveButton("حذف") { _, _ -> vault.delete(id); gallery() }
                        .setNegativeButton("إلغاء", null).create()
                    dialog?.window?.addFlags(FLAG_SECURE); dialog?.show()
                }
                .setNeutralButton("إغلاق", null).create()
            dialog?.window?.addFlags(FLAG_SECURE)
            dialog?.show()
        }
    }

    internal fun pick(i: Intent, code: Int) { picking = true; startActivityForResult(i, code) }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        picking = false
        val k = key ?: return
        if (result != RESULT_OK || data == null) return
        if (code == 3) { data.data?.let { backup(k, it) }; return }
        if (code == 4) { data.data?.let { askRestore(k, it) }; return }
        if (code == 2) {
            val uri = data.data ?: return
            val id = exportId
            background({ contentResolver.openOutputStream(uri)!!.use { it.write(vault.load(k, id)) } }) {
                toast("تم الاستخراج")
            }
            return
        }
        val clip = data.clipData
        val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
        toast("جارٍ التشفير…")
        background({
            uris.forEach { uri ->
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                val thumb = ByteArrayOutputStream()
                decode(bytes, 320).compress(Bitmap.CompressFormat.JPEG, 80, thumb)
                vault.add(k, contentResolver.getType(uri) ?: "image/jpeg", bytes, thumb.toByteArray())
            }
        }) { toast("تم الحفظ. احذف الأصل من المعرض بنفسك"); gallery() }
    }
}
