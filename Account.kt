package com.vault.photos

import android.app.AlertDialog
import android.net.Uri
import android.text.InputType
import android.util.Base64
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.EditText
import android.widget.ScrollView
import org.json.JSONObject
import java.io.*
import javax.crypto.spec.SecretKeySpec

private fun AlertDialog.Builder.secure() = create().apply { window?.addFlags(FLAG_SECURE); show() }
private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

fun MainActivity.backup(key: SecretKeySpec, uri: Uri) = background({
    DataOutputStream(contentResolver.openOutputStream(uri)!!.buffered()).use { out ->
        val (salt, chk) = vault.meta()
        out.writeInt(salt.size); out.write(salt); out.writeInt(chk.size); out.write(chk)
        val all = vault.uids()
        out.writeInt(all.size)
        all.forEach { vault.write(out, it) }
    }
}) { toast("تم حفظ النسخة المشفرة") }

fun MainActivity.askRestore(key: SecretKeySpec, uri: Uri) {
    val p = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
    AlertDialog.Builder(this).setTitle("كلمة سر الخزنة وقت النسخ").setView(p)
        .setPositiveButton("استعادة") { _, _ ->
            val pass = p.text.toString().toCharArray()
            background({
                DataInputStream(contentResolver.openInputStream(uri)!!.buffered()).use { inp ->
                    val (salt, chk) = List(2) { ByteArray(inp.readInt()).also { inp.readFully(it) } }
                    val old = vault.derive(pass, salt)
                    vault.open(old, chk) // يفشل إن كانت كلمة السر خاطئة
                    repeat(inp.readInt()) { vault.read(inp, key, old) }
                }
            }) { toast("تمت الاستعادة"); gallery() }
        }.secure()
}

fun MainActivity.account() {
    if (Cloud.token != null) return menu()
    val box = column()
    val email = EditText(this).apply { hint = "البريد الإلكتروني" }
    val pass = EditText(this).apply {
        hint = "كلمة سر الحساب"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    box.addView(email); box.addView(pass)
    fun go(new: Boolean) = background({ Cloud.sign(email.text.toString().trim(), pass.text.toString(), new) }) { menu() }
    AlertDialog.Builder(this).setTitle("تسجيل الدخول").setView(box)
        .setPositiveButton("دخول") { _, _ -> go(false) }
        .setNegativeButton("حساب جديد") { _, _ -> go(true) }.secure()
}

private fun MainActivity.menu() = background({ Cloud.rows("profiles?id=eq.${Cloud.user}").getJSONObject(0) }) { me ->
    if (key == null) return@background
    val box = column()
    val until = if (me.isNull("paid_until")) "غير مشترك" else "الاشتراك حتى " + me.getString("paid_until").take(10)
    box.addView(button("مزامنة الآن") { sync() })
    if (me.getBoolean("is_admin")) box.addView(button("لوحة الأدمن") { admin() })
    box.addView(button("تسجيل الخروج") { Cloud.token = null; toast("تم الخروج") })
    AlertDialog.Builder(this).setTitle(until).setView(box).setNegativeButton("إغلاق", null).secure()
}

private fun MainActivity.sync() {
    val k = key ?: return
    toast("جارٍ المزامنة…")
    background({
        val me = Cloud.rows("profiles?id=eq.${Cloud.user}").getJSONObject(0)
        val (salt, chk) = vault.meta()
        if (me.isNull("salt")) {
            Cloud.json("PATCH", "/rest/v1/profiles?id=eq.${Cloud.user}", JSONObject().put("salt", b64(salt)).put("chk", b64(chk)))
        } else if (me.getString("salt") != b64(salt)) {
            check(vault.uids().isEmpty()) { "مفتاح هذا الهاتف مختلف. خذ نسخة احتياطية، ثم امسح بيانات التطبيق وزامن قبل إضافة صور" }
            vault.setMeta(unb64(me.getString("salt")), unb64(me.getString("chk")))
            return@background true
        }
        val rows = Cloud.rows("photos?select=uid,deleted")
        val remote = (0 until rows.length()).associate {
            rows.getJSONObject(it).run { getString("uid") to getBoolean("deleted") }
        }
        fun file(uid: String) = "/storage/v1/object/vault/${Cloud.user}/$uid"
        fun mark(uid: String, deleted: Boolean) = Cloud.json("POST", "/rest/v1/photos",
            JSONObject().put("user_id", Cloud.user).put("uid", uid).put("deleted", deleted))

        vault.gone().filter { remote[it] == false }.forEach { mark(it, true); Cloud.call("DELETE", file(it)) }
        remote.filterValues { it }.keys.forEach { uid -> vault.idOf(uid)?.let { vault.delete(it) } }
        vault.uids().filter { it !in remote }.forEach { uid ->
            val buf = ByteArrayOutputStream()
            vault.write(DataOutputStream(buf), uid)
            Cloud.call("POST", file(uid), buf.toByteArray(), "application/octet-stream")
            mark(uid, false)
        }
        val have = vault.uids().toSet() + vault.gone()
        remote.filter { !it.value && it.key !in have }.keys.forEach {
            vault.read(DataInputStream(Cloud.call("GET", file(it)).inputStream()), k)
        }
        false
    }) { joined ->
        if (joined) { key = null; lockScreen(); toast("افتح بكلمة سر خزنة هاتفك الأول ثم زامن") }
        else { toast("تمت المزامنة"); gallery() }
    }
}

private fun MainActivity.admin() = background({ Cloud.rows("profiles?select=id,email,paid_until&order=email") }) { users ->
    if (key == null) return@background
    val box = column()
    for (i in 0 until users.length()) {
        val u = users.getJSONObject(i)
        val date = if (u.isNull("paid_until")) "—" else u.getString("paid_until").take(10)
        box.addView(button("${u.getString("email")}\n$date") { _ ->
            fun extend(days: Int) = background({
                Cloud.json("POST", "/rest/v1/rpc/extend", JSONObject().put("target", u.getString("id")).put("days", days))
            }) { toast("تم التحديث") }
            AlertDialog.Builder(this).setTitle(u.getString("email"))
                .setPositiveButton("تفعيل 30 يوماً") { _, _ -> extend(30) }
                .setNegativeButton("إيقاف الاشتراك") { _, _ -> extend(0) }.secure()
        })
    }
    AlertDialog.Builder(this).setTitle("المشتركون").setView(ScrollView(this).apply { addView(box) }).secure()
}
