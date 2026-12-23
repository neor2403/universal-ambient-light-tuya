package com.vasmarfas.UniversalAmbientLight.common.util

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Vérifie les mises à jour sur les GitHub Releases du dépôt et installe l'APK
 * téléchargé. Ces boîtiers sont installés en sideload (hors Play Store) : la mise
 * à jour Play Core ne peut pas les atteindre, d'où ce canal direct.
 *
 * Le téléchargement est écrit dans le cache, puis l'installation passe par
 * l'intention système (l'utilisateur confirme sur la TV). Rien n'est installé sans
 * confirmation, et le téléchargement se fait en un seul fichier APK.
 */
object AppUpdater {

    /** Une release GitHub plus récente que la version installée. */
    data class Update(
        val versionName: String,
        val versionCode: Long,
        val apkUrl: String,
        val notes: String,
    )

    private const val TAG = "AppUpdater"

    // Dépôt des releases. Le tag doit être sous la forme vX.Y.Z pour être comparé.
    private const val REPO = "neor2403/universal-ambient-light-tuya"

    // Vérification au plus toutes les 12 h (voir MainActivity).
    const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

    /**
     * Récupère la dernière release et renvoie l'APK à installer si elle est plus
     * récente que [currentVersionCode] (code issu du nom de version, voir
     * AppUpdater.versionCodeOf). Renvoie null si aucune mise à jour.
     */
    @Throws(IOException::class)
    fun fetchUpdate(currentVersionCode: Long, timeoutMs: Int = 15_000): Update? {
        val json = getJson("https://api.github.com/repos/$REPO/releases/latest", timeoutMs)
        val candidate = parseRelease(json) ?: return null
        return candidate.takeIf { it.versionCode > currentVersionCode }
    }

    /** Parse une réponse `GET /repos/{owner}/{repo}/releases/latest`. */
    fun parseRelease(json: JSONObject): Update? {
        val tag = json.optString("tag_name", "").orEmpty().trim()
        val versionName = tag.removePrefix("v").trim()
        if (versionName.isEmpty() || json.optBoolean("draft", false) ||
            json.optBoolean("prerelease", false)
        ) {
            return null
        }
        val code = versionCodeOf(versionName)
        val assets = json.optJSONArray("assets") ?: return null
        var apkUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").orEmpty().lowercase()
            if (name.endsWith(".apk")) {
                apkUrl = asset.optString("browser_download_url", "").orEmpty()
                break
            }
        }
        if (apkUrl.isNullOrEmpty()) return null
        return Update(
            versionName = versionName,
            versionCode = code,
            apkUrl = apkUrl,
            notes = json.optString("body", "").orEmpty().trim(),
        )
    }

    /**
     * Même calcul que `getVersionCodeFrom` dans build.gradle.kts (MAJOR | MINOR(2)
     * | PATCH(2) | BUILD(3), BUILD ignoré ici) : on compare sur le code de version
     * de production, le numéro de build CI n'a pas de sens côté client.
     */
    fun versionCodeOf(versionName: String): Long {
        val clean = versionName.substringBefore("-").trim().removePrefix("v").trim()
        val parts = clean.split(".").map { it.toIntOrNull() ?: 0 }
        val major = parts.getOrElse(0) { 0 }.toLong()
        val minor = parts.getOrElse(1) { 0 }.toLong()
        val patch = parts.getOrElse(2) { 0 }.toLong()
        return (major * 10_000_000L) + (minor * 100_000L) + (patch * 1_000L)
    }

    /** Télécharge [url] dans [target] (écrasé). Renvoie la taille reçue. */
    @Throws(IOException::class)
    fun download(url: String, target: File, timeoutMs: Int = 120_000): Long {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "UniversalAmbientLight-Android")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code pour $url")
            target.parentFile?.mkdirs()
            val input: InputStream = connection.inputStream
            return input.use { stream ->
                target.outputStream().use { output -> stream.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun getJson(url: String, timeoutMs: Int): JSONObject {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "UniversalAmbientLight-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code pour $url")
            val text = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    /** Vrai si le fichier téléchargé a la taille attendue (le cas échéant). */
    fun hasExpectedSize(file: File, expected: Long): Boolean =
        expected <= 0L || file.length() == expected
}
