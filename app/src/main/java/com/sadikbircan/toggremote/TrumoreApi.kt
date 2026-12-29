package com.sadikbircan.toggremote

import android.net.Uri
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TrumoreTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long
)

data class TrumoreVehicle(
    val vin: String,
    val name: String
)

data class VehicleSnapshot(
    val batteryPercent: String?,
    val estimatedRangeKm: String?,
    val softwareVersion: String?,
    val updatedAt: String?
)

class TrumoreApi {
    companion object {
        private const val AUTH_BASE = "https://toggid.togg.cloud"
        private const val REALM = "$AUTH_BASE/auth/realms/toggid"
        private const val CLIENT_ID = "super-app"
        private const val REDIRECT_URI = "superapp://prod/callback"
        private const val AUTH_EXEC_ID = "e2532009-5929-4219-9c18-350b8f440054"
        private const val VEHICLES_URL = "https://navigation-api.togg.cloud/v/api/Vehicles"
        private const val VEHICLE_INFO_URL = "https://tva-api.togg.cloud/info/api/v3/VehicleInfo"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 15) Chrome/131"
    }

    private val cookieJar = object : CookieJar {
        private val cookies = mutableMapOf<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            this.cookies[url.host] = (this.cookies[url.host].orEmpty() + cookies).distinctBy { it.name }
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies[url.host].orEmpty()
    }

    private val normalClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val redirectClient = normalClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private var tokens: TrumoreTokens? = null

    fun restore(saved: TrumoreTokens) {
        tokens = saved
    }

    fun currentTokens(): TrumoreTokens? = tokens

    fun clearSession() {
        tokens = null
    }

    fun accessTokenForRequests(): String = ensureToken()

    @Throws(IOException::class)
    fun login(username: String, password: String): TrumoreTokens {
        val verifier = randomUrlSafe(32)
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val state = randomUrlSafe(16)
        val nonce = randomUrlSafe(16)

        val authUrl = "$REALM/protocol/openid-connect/auth".toHttpUrl().newBuilder()
            .addQueryParameter("client_id", CLIENT_ID)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", "openid profile email roles")
            .addQueryParameter("redirect_uri", REDIRECT_URI)
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("ui_locales", "tr")
            .addQueryParameter("country", "tur")
            .build()

        val authPage = execute(
            normalClient.newCall(
                Request.Builder().url(authUrl).header("User-Agent", USER_AGENT).get().build()
            )
        )
        val authenticatePath = Regex("\"url\"\\s*:\\s*\"([^\"]+login-actions/authenticate[^\"]*)\"")
            .find(authPage)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: throw IOException("Trumore giriş sayfası tanınamadı (authenticate URL bulunamadı).")
        val authenticateUrl = if (authenticatePath.startsWith("http")) authenticatePath else AUTH_BASE + authenticatePath

        val quickLoginHtml = execute(
            normalClient.newCall(
                Request.Builder().url(authenticateUrl).header("User-Agent", USER_AGENT)
                    .post(FormBody.Builder().add("authExecId", AUTH_EXEC_ID).build()).build()
            )
        )
        val loginAction = Regex("\"loginAction\"\\s*:\\s*\"([^\"]+)\"")
            .find(quickLoginHtml)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: throw IOException("Trumore giriş formu bulunamadı.")

        val execution = Regex("[?&]execution=([0-9a-fA-F-]{36})")
            .find(loginAction)?.groupValues?.get(1)
            ?: throw IOException("Trumore giriş oturumu (execution) alınamadı.")
        val finalLoginUrl = if (loginAction.startsWith("http")) loginAction else AUTH_BASE + loginAction

        val loginRequest = Request.Builder().url(finalLoginUrl).header("User-Agent", USER_AGENT)
            .post(
                FormBody.Builder()
                    .add("username", username)
                    .add("password", password)
                    .add("execution", execution)
                    .add("action_type", "quick_login")
                    .add("submit", "Log in")
                    .build()
            ).build()
        val loginResponse = redirectClient.newCall(loginRequest).execute()
        val loginStatus = loginResponse.code
        val location = loginResponse.header("Location").orEmpty()
        val loginErrorBody = loginResponse.body?.string().orEmpty()
        loginResponse.close()
        if (loginStatus == 401 || loginStatus == 403 ||
            containsInvalidCredentialsMessage(loginErrorBody)) {
            throw IOException("Kullanıcı adı veya şifre hatalı.")
        }
        if (loginStatus !in 300..399 || location.isBlank()) {
            throw IOException(
                "Trumore giriş adımı tamamlanamadı (HTTP $loginStatus). " +
                    "Bağlantınızı kontrol edip tekrar deneyin."
            )
        }
        val callback = Uri.parse(location)
        val returnedState = callback.getQueryParameter("state")
        if (returnedState != null && returnedState != state) {
            throw IOException("Trumore oturum doğrulaması başarısız oldu.")
        }
        val code = callback.getQueryParameter("code")
            ?: throw IOException("Trumore yetkilendirme kodu alınamadı.")

        val tokenBody = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", REDIRECT_URI)
            .add("client_id", CLIENT_ID)
            .add("code_verifier", verifier)
            .build()
        return requestTokens(tokenBody)
    }

    private fun containsInvalidCredentialsMessage(html: String): Boolean {
        val normalized = html
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)
        val knownMessages = listOf(
            "invalid username or password",
            "invalid user credentials",
            "incorrect username or password",
            "kullanıcı adı veya şifre hatalı",
            "kullanıcı adı ya da şifre hatalı",
            "geçersiz kullanıcı adı veya şifre",
            "e-posta veya şifre hatalı"
        )
        return knownMessages.any(normalized::contains)
    }

    @Throws(IOException::class)
    private fun refresh(): TrumoreTokens {
        val refresh = tokens?.refreshToken ?: throw IOException("Oturum süresi doldu. Yeniden giriş yapın.")
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .add("client_id", CLIENT_ID)
            .build()
        return requestTokens(body)
    }

    private fun requestTokens(body: FormBody): TrumoreTokens {
        val request = Request.Builder()
            .url("$REALM/protocol/openid-connect/token")
            .header("User-Agent", USER_AGENT)
            .post(body)
            .build()
        val json = execute(normalClient.newCall(request))
        val obj = JSONObject(json)
        val now = System.currentTimeMillis() / 1000
        val result = TrumoreTokens(
            accessToken = obj.getString("access_token"),
            refreshToken = obj.optString("refresh_token").ifBlank { tokens?.refreshToken.orEmpty() },
            expiresAt = now + obj.optLong("expires_in", 300)
        )
        if (result.refreshToken.isBlank()) throw IOException("Trumore yenileme anahtarı döndürmedi.")
        tokens = result
        return result
    }

    @Throws(IOException::class)
    private fun ensureToken(): String {
        val current = tokens
        if (current == null) throw IOException("Önce Trumore hesabınıza giriş yapın.")
        if (current.expiresAt > System.currentTimeMillis() / 1000 + 60) return current.accessToken
        return refresh().accessToken
    }

    @Throws(IOException::class)
    fun vehicles(): List<TrumoreVehicle> {
        var response = authorizedGet(VEHICLES_URL)
        if (response.code == 401) {
            response.close()
            refresh()
            response = authorizedGet(VEHICLES_URL)
        }
        response.use {
            if (!it.isSuccessful) throw IOException("Araç listesi alınamadı (HTTP ${it.code}).")
            val raw = it.body?.string().orEmpty()
            return parseVehicles(raw)
        }
    }

    @Throws(IOException::class)
    fun vehicleSnapshot(vin: String): VehicleSnapshot {
        fun fetch(): okhttp3.Response {
            val url = VEHICLE_INFO_URL.toHttpUrl().newBuilder()
                .addQueryParameter("vin", vin).build()
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer ${ensureToken()}")
                .header("User-Agent", USER_AGENT).get().build()
            return normalClient.newCall(request).execute()
        }
        var response = fetch()
        if (response.code == 401) {
            response.close()
            refresh()
            response = fetch()
        }
        response.use {
            if (!it.isSuccessful) throw IOException("Araç bilgileri alınamadı (HTTP ${it.code}).")
            return parseSnapshot(JSONObject(it.body?.string().orEmpty()))
        }
    }

    private fun authorizedGet(url: String): okhttp3.Response {
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer ${ensureToken()}")
            .header("User-Agent", USER_AGENT).get().build()
        return normalClient.newCall(request).execute()
    }

    private fun parseVehicles(raw: String): List<TrumoreVehicle> {
        val root = raw.trim()
        val array = when {
            root.startsWith("[") -> JSONArray(root)
            root.startsWith("{") -> {
                val obj = JSONObject(root)
                sequenceOf("data", "vehicles", "result", "items")
                    .mapNotNull { key -> obj.optJSONArray(key) }
                    .firstOrNull()
                    ?: throw IOException("Trumore araç listesi beklenen biçimde değil.")
            }
            else -> throw IOException("Trumore araç listesi boş veya geçersiz.")
        }
        val result = mutableListOf<TrumoreVehicle>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val vin = firstString(item, "vinNumber", "vin", "VIN", "vehicleIdentificationNumber", "chassisNumber")
            if (vin.isBlank()) continue
            val name = firstString(item, "name", "vehicleName", "modelName", "model", "commercialName")
                .ifBlank { "TOGG T10X" }
            result += TrumoreVehicle(vin, name)
        }
        if (result.isEmpty()) throw IOException("Hesapta araç bulunamadı veya VIN alanı tanınmadı.")
        return result
    }

    private fun parseSnapshot(root: JSONObject): VehicleSnapshot {
        val telemetry = root.optJSONObject("telemetry") ?: JSONObject()
        val battery = content(telemetry, "battery")
        val range = content(telemetry, "vehicleRange")
        val batteryValue = nestedString(battery, "batteryStateOfCharge", "batteryStateOfChargeValue")
        val rangeValue = nestedString(range, "estRange", "range")
        val version = root.optJSONObject("versionInfo")?.optString("version")?.takeIf { it.isNotBlank() }
        val updated = telemetry.optString("updatedOn").takeIf { it.isNotBlank() }
            ?: root.optString("timestamp").takeIf { it.isNotBlank() }
        return VehicleSnapshot(
            batteryPercent = batteryValue?.let { "$it%" },
            estimatedRangeKm = rangeValue?.toDoubleOrNull()?.takeIf { it < 900 }?.let { "${it.toInt()} km" },
            softwareVersion = version,
            updatedAt = updated
        )
    }

    private fun content(parent: JSONObject, key: String): JSONObject =
        parent.optJSONObject(key)?.optJSONObject("content") ?: JSONObject()

    private fun nestedString(parent: JSONObject, outer: String, inner: String): String? {
        val node = parent.optJSONObject(outer) ?: return null
        val value = node.opt(inner) ?: node.opt("value") ?: return null
        return when (value) {
            is JSONObject -> value.opt("value")?.toString()
            else -> value.toString()
        }?.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String =
        keys.firstNotNullOfOrNull { key ->
            obj.opt(key)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        }.orEmpty()

    private fun execute(call: okhttp3.Call): String {
        call.execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("Trumore isteği başarısız (HTTP ${response.code}).")
            return body
        }
    }

    private fun randomUrlSafe(bytes: Int): String {
        val value = ByteArray(bytes)
        SecureRandom().nextBytes(value)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value)
    }
}
