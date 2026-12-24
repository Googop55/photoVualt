package com.vault.photos

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Cloud {
    // ضع هنا قيم مشروعك من Supabase (المفتاح العام anon فقط، وليس service_role)
    private const val BASE = "https://mrwdbbapcoygsapefbxy.supabase.co/rest/v1/"
    private const val ANON = "sb_publishable_kq31E1TbwptMRenlMRFhYw_iHsY-tbd"
    var token: String? = null
    var user = ""

    fun call(method: String, path: String, body: ByteArray? = null, type: String = "application/json"): ByteArray {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("apikey", ANON)
        c.setRequestProperty("Authorization", "Bearer ${token ?: ANON}")
        c.setRequestProperty("Content-Type", type)
        c.setRequestProperty("Prefer", "resolution=merge-duplicates")
        c.setRequestProperty("x-upsert", "true")
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body) } }
        if (c.responseCode >= 300) error("${c.responseCode} ${c.errorStream?.use { String(it.readBytes()) }}")
        return c.inputStream.use { it.readBytes() }
    }
    fun json(method: String, path: String, o: JSONObject) = String(call(method, path, o.toString().toByteArray()))
    fun rows(path: String) = JSONArray(String(call("GET", "/rest/v1/$path")))

    fun sign(email: String, pass: String, new: Boolean) {
        token = null
        val o = JSONObject().put("email", email).put("password", pass)
        if (new) json("POST", "/auth/v1/signup", o)
        val r = JSONObject(json("POST", "/auth/v1/token?grant_type=password", o))
        token = r.getString("access_token")
        user = r.getJSONObject("user").getString("id")
    }
}
