package com.vasmarfas.UniversalAmbientLight.common.network

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Minimal Tuya Cloud client: login with the IoT project credentials and the device
 * list with the local keys, the same calls as tinytuya.Cloud.getdevices. The
 * credentials belong to the user's project on the Tuya IoT platform
 * (https://iot.tuya.com); nothing is sent anywhere else.
 */
object TuyaCloud {

    data class Device(
        val id: String,
        val name: String,
        val localKey: String,
        val ip: String,
        val version: String,
        val productName: String,
    )

    private const val EMPTY_SHA256 =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    /**
     * Devices of the project, with their local key. [region] is the Tuya data centre:
     * eu, us, cn, in or sg.
     */
    @Throws(IOException::class)
    fun devices(accessId: String, accessSecret: String, region: String): List<Device> {
        val host = host(region)
        val token = token(host, accessId, accessSecret)
        val devices = LinkedHashMap<String, Device>()

        // Every device of the project, then the per-user list which carries the local keys
        val users = LinkedHashSet<String>()
        var lastRowKey: String? = null
        var hasMore = true
        var page = 0
        while (hasMore && page++ < 20) {
            val query = "size=50" + (lastRowKey?.let { "&last_row_key=${encode(it)}" } ?: "")
            val json = call(
                host, "/v1.0/iot-01/associated-users/devices?$query",
                accessId, accessSecret, token
            )
            if (!json.optBoolean("success")) {
                throw IOException(json.optString("msg", "Tuya: device list failed"))
            }
            val result = json.getJSONObject("result")
            val array = result.optJSONArray("devices") ?: break
            for (i in 0 until array.length()) {
                val device = array.getJSONObject(i)
                device.optString("uid").takeIf { it.isNotEmpty() }?.let { users.add(it) }
                add(devices, device)
            }
            hasMore = result.optBoolean("has_more", false)
            lastRowKey = result.optString("last_row_key").takeIf { it.isNotEmpty() }
            if (lastRowKey == null) hasMore = false
        }

        for (uid in users) {
            val json = call(
                host,
                "/v1.3/iot-03/devices?page_size=75&source_type=tuyaUser&source_id=${encode(uid)}",
                accessId, accessSecret, token
            )
            if (!json.optBoolean("success")) continue
            val result = json.getJSONObject("result")
            val array = result.optJSONArray("list") ?: continue
            for (i in 0 until array.length()) add(devices, array.getJSONObject(i))
        }
        return devices.values.toList()
    }

    private fun add(devices: LinkedHashMap<String, Device>, json: JSONObject) {
        val id = json.optString("id")
        if (id.isEmpty()) return
        devices[id] = Device(
            id = id,
            name = json.optString("name"),
            localKey = json.optString("local_key"),
            ip = json.optString("ip"),
            version = json.optString("version"),
            productName = json.optString("product_name"),
        )
    }

    @Throws(IOException::class)
    private fun token(host: String, accessId: String, accessSecret: String): String {
        val json = call(host, "/v1.0/token?grant_type=1", accessId, accessSecret, null)
        if (!json.optBoolean("success")) {
            throw IOException(json.optString("msg", "Tuya: login failed"))
        }
        return json.getJSONObject("result").getString("access_token")
    }

    /**
     * GET with the Tuya signature: HMAC-SHA256 of client id, token, timestamp, method,
     * body hash, headers and path. Same algorithm as tinytuya (new sign algorithm).
     */
    @Throws(IOException::class)
    private fun call(
        host: String,
        path: String,
        accessId: String,
        accessSecret: String,
        token: String?,
    ): JSONObject {
        val timestamp = System.currentTimeMillis().toString()
        val stringToSign = buildString {
            append(accessId)
            if (token != null) append(token)
            append(timestamp)
            append("GET\n")
            append(EMPTY_SHA256)
            append("\n")
            append("\n")
            append(path)
        }
        val sign = hmac(accessSecret, stringToSign)
        val connection = URL("https://$host$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("client_id", accessId)
            connection.setRequestProperty("sign", sign)
            connection.setRequestProperty("t", timestamp)
            connection.setRequestProperty("sign_method", "HMAC-SHA256")
            connection.setRequestProperty("mode", "cors")
            if (token != null) connection.setRequestProperty("access_token", token)
            val text = connection.inputStream.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun hmac(secret: String, data: String): String =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
            doFinal(data.toByteArray()).joinToString("") { "%02X".format(it) }
        }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun host(region: String): String = when (region.trim().lowercase()) {
        "us" -> "openapi.tuyaus.com"
        "cn", "china" -> "openapi.tuyacn.com"
        "in" -> "openapi.tuyain.com"
        "sg" -> "openapi-sg.iotbing.com"
        else -> "openapi.tuyaeu.com"
    }
}
