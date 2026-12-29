package com.sadikbircan.toggremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private data class AppUiState(
    val loading: Boolean = false,
    val connected: Boolean = false,
    val email: String = "",
    val password: String = "",
    val error: String? = null,
    val vehicle: TrumoreVehicle? = null,
    val snapshot: VehicleSnapshot? = null,
    val climateBusy: Boolean = false,
    val climateTemperature: Float = 22f,
    val climateStatus: ClimateStatus? = null,
    val climateAwaitingStatus: Boolean = false,
    val climateMessage: String? = null,
    val timeZoneId: String = ""
)

class MainActivity : ComponentActivity() {
    private val api = TrumoreApi()
    private lateinit var tokenStore: SecureTokenStore
    private var uiState by mutableStateOf(AppUiState())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tokenStore = SecureTokenStore(this)
        val settings = getSharedPreferences("app_settings", MODE_PRIVATE)
        uiState = uiState.copy(timeZoneId = settings.getString("time_zone_id", "").orEmpty())
        setContent {
            ToggRemoteScreen(
                state = uiState,
                onEmailChange = { uiState = uiState.copy(email = it) },
                onPasswordChange = { uiState = uiState.copy(password = it) },
                onLogin = { login() },
                onRefresh = { refreshVehicleData() },
                onLogout = { logout() },
                onClimate = { enabled -> sendClimate(enabled) },
                onClimateStatus = { queryClimateStatus() },
                onTemperatureChange = { uiState = uiState.copy(climateTemperature = it) },
                onTimeZoneChange = { zoneId ->
                    settings.edit().putString("time_zone_id", zoneId).apply()
                    uiState = uiState.copy(timeZoneId = zoneId)
                }
            )
        }

        tokenStore.load()?.let { saved ->
            api.restore(saved)
            refreshVehicleData()
        }
    }

    private fun login() {
        val email = uiState.email.trim()
        val password = uiState.password
        if (email.isBlank() || password.isBlank()) {
            uiState = uiState.copy(error = "E-posta ve şifre alanlarını doldurun.")
            return
        }

        api.clearSession()
        tokenStore.clear()
        uiState = uiState.copy(loading = true, connected = false, vehicle = null, snapshot = null, error = null)
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val tokens = api.login(email, password)
                    tokenStore.save(tokens)
                    val vehicle = api.vehicles().firstOrNull()
                    val snapshot = vehicle?.let { api.vehicleSnapshot(it.vin) }
                    tokenStore.save(api.currentTokens() ?: tokens)
                    Pair(vehicle, snapshot)
                }
                uiState = uiState.copy(
                    loading = false,
                    connected = true,
                    password = "",
                    vehicle = result.first,
                    snapshot = result.second,
                    error = if (result.first == null) "Hesap bağlandı ancak araç listesi boş döndü." else null
                )
            } catch (error: Exception) {
                uiState = uiState.copy(
                    loading = false,
                    connected = api.currentTokens() != null,
                    password = "",
                    error = error.message ?: "Bağlantı sırasında bilinmeyen bir hata oluştu."
                )
            }
        }
    }

    private fun refreshVehicleData() {
        uiState = uiState.copy(loading = true, error = null)
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val vehicles = api.vehicles()
                    val vehicle = vehicles.firstOrNull()
                    val snapshot = vehicle?.let { api.vehicleSnapshot(it.vin) }
                    api.currentTokens()?.let(tokenStore::save)
                    Pair(vehicle, snapshot)
                }
                uiState = uiState.copy(
                    loading = false,
                    connected = true,
                    vehicle = result.first,
                    snapshot = result.second,
                    error = if (result.first == null) "Trumore hesabında araç bulunamadı." else null
                )
            } catch (error: Exception) {
                uiState = uiState.copy(
                    loading = false,
                    connected = api.currentTokens() != null,
                    error = error.message ?: "Araç bilgileri alınamadı."
                )
            }
        }
    }

    private fun sendClimate(enabled: Boolean) {
        val vin = uiState.vehicle?.vin ?: return
        val temperature = uiState.climateTemperature
        uiState = uiState.copy(climateBusy = true, climateMessage = null)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val token = api.accessTokenForRequests()
                    TrumoreClimate(this@MainActivity, token).setClimate(vin, enabled, temperature)
                    api.currentTokens()?.let(tokenStore::save)
                }
                uiState = uiState.copy(
                    climateBusy = false,
                    climateStatus = null,
                    climateAwaitingStatus = true,
                    climateMessage = if (enabled) "Komut tamamlandı; birkaç dakika sonra araç durumunu yeniden sorgulayın." else "Kapatma komutu tamamlandı; araç durumunu yeniden sorgulayın."
                )
            } catch (error: Exception) {
                uiState = uiState.copy(
                    climateBusy = false,
                    climateStatus = null,
                    climateAwaitingStatus = true,
                    climateMessage = error.message ?: "Klima komutu gönderilemedi. Önce araç durumunu sorgulayın."
                )
            }
        }
    }

    private fun queryClimateStatus() {
        val vin = uiState.vehicle?.vin ?: return
        uiState = uiState.copy(climateBusy = true, climateMessage = null)
        lifecycleScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    val token = api.accessTokenForRequests()
                    val result = TrumoreClimate(this@MainActivity, token).getStatus(vin)
                    api.currentTokens()?.let(tokenStore::save)
                    result
                }
                uiState = uiState.copy(
                    climateBusy = false,
                    climateStatus = status,
                    climateAwaitingStatus = false,
                    climateTemperature = status.targetCelsius?.coerceIn(16f, 28f)
                        ?: uiState.climateTemperature
                )
            } catch (error: Exception) {
                uiState = uiState.copy(
                    climateBusy = false,
                    climateMessage = error.message ?: "Klima durumu alınamadı."
                )
            }
        }
    }

    private fun logout() {
        tokenStore.clear()
        api.clearSession()
        uiState = AppUiState()
    }
}

@Composable
private fun ToggRemoteScreen(
    state: AppUiState,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onLogin: () -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onClimate: (Boolean) -> Unit,
    onClimateStatus: () -> Unit,
    onTemperatureChange: (Float) -> Unit,
    onTimeZoneChange: (String) -> Unit
) {
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text("TOGG REMOTE", fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary)
                Text("Aracınız cebinizde.", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text("2026 T10X • TruOS 2.2.0 için geliştirme sürümü",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)

                if (!state.connected) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Trumore hesabı", fontWeight = FontWeight.SemiBold)
                            Text("Giriş bilgileri yalnızca bağlantı için kullanılır. Şifre uygulamada saklanmaz.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedTextField(
                                value = state.email,
                                onValueChange = onEmailChange,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("E-posta / kullanıcı adı") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                            )
                            OutlinedTextField(
                                value = state.password,
                                onValueChange = onPasswordChange,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Şifre") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation()
                            )
                            Button(onClick = onLogin, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                                Text("Trumore hesabına bağlan")
                            }
                        }
                    }
                } else {
                    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Araç bağlantısı", fontWeight = FontWeight.SemiBold)
                            Text(state.vehicle?.name ?: if (state.loading) "Araç bilgisi alınıyor…" else "Araç bilgisi alınamadı")
                            if (state.loading) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CircularProgressIndicator()
                                    Text("Trumore araç listesi sorgulanıyor…")
                                }
                            }
                            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            state.vehicle?.let {
                                Text("Şasi: ${it.vin}", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = onRefresh, enabled = !state.loading) { Text("Yenile") }
                                OutlinedButton(onClick = onLogout, enabled = !state.loading) { Text("Hesaptan çıkış") }
                            }
                        }
                    }

                    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Araç bilgileri", fontWeight = FontWeight.SemiBold)
                            Text("Batarya: ${state.snapshot?.batteryPercent ?: "—"}")
                            Text("Tahmini menzil: ${state.snapshot?.estimatedRangeKm ?: "—"}")
                            Text("Yazılım: ${state.snapshot?.softwareVersion ?: "—"}")
                            state.snapshot?.updatedAt?.let {
                                Text("Son bilgi zamanı: ${formatTimestamp(it, state.timeZoneId)}",
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    var timeZoneMenuExpanded by remember { mutableStateOf(false) }
                    val selectedTimeZone = TIME_ZONE_OPTIONS.firstOrNull { it.second == state.timeZoneId }
                        ?: TIME_ZONE_OPTIONS.first()
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Bölge ve saat dilimi", fontWeight = FontWeight.SemiBold)
                        Text("Araçtan gelen son bilgi zamanı burada seçtiğiniz saat dilimine göre gösterilir.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                        Box {
                            OutlinedButton(onClick = { timeZoneMenuExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                                Text(selectedTimeZone.first + "  (" +
                                    (if (state.timeZoneId.isBlank()) ZoneId.systemDefault().id else state.timeZoneId) + ")")
                            }
                            DropdownMenu(
                                expanded = timeZoneMenuExpanded,
                                onDismissRequest = { timeZoneMenuExpanded = false },
                                modifier = Modifier.heightIn(max = 360.dp)
                            ) {
                                TIME_ZONE_OPTIONS.forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option.first) },
                                        onClick = {
                                            onTimeZoneChange(option.second)
                                            timeZoneMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Uzaktan klima", fontWeight = FontWeight.SemiBold)
                        Text(
                            state.climateStatus?.let {
                                if (it.active) "Araçtan bildirilen durum: Açık" else "Araçtan bildirilen durum: Kapalı"
                            } ?: "Klima durumu henüz sorgulanmadı.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val climateIsActive = state.climateStatus?.active == true
                        val climateControlLocked = climateIsActive || state.climateAwaitingStatus
                        Text(
                            if (climateIsActive) {
                                "Araç hedef sıcaklığı: ${state.climateStatus?.targetCelsius?.toInt() ?: state.climateTemperature.toInt()} °C"
                            } else {
                                "Başlangıç sıcaklığı: ${state.climateTemperature.toInt()} °C"
                            }
                        )
                        Slider(
                            value = state.climateTemperature,
                            onValueChange = onTemperatureChange,
                            valueRange = 16f..28f,
                            steps = 11,
                            enabled = state.connected && !state.climateBusy && !climateControlLocked
                        )
                        if (climateIsActive) {
                            Text(
                                "Klima çalışırken hedef sıcaklık değiştirilemez. Yeni hedefi klima kapandıktan sonra seçebilirsiniz.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (state.climateAwaitingStatus) {
                            Text(
                                "Komut gönderildikten sonra araç durumunu yeniden sorgulayın. Doğrulama yapılana kadar sıcaklık seçimi kilitlidir.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { onClimate(true) },
                                enabled = state.connected && state.vehicle != null && !state.climateBusy,
                                modifier = Modifier.weight(1f)
                            ) { Text("Klimayı aç") }
                            OutlinedButton(
                                onClick = { onClimate(false) },
                                enabled = state.connected && state.vehicle != null && !state.climateBusy,
                                modifier = Modifier.weight(1f)
                            ) { Text("Klimayı kapat") }
                        }
                        OutlinedButton(
                            onClick = onClimateStatus,
                            enabled = state.connected && state.vehicle != null && !state.climateBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Klima durumunu sorgula") }
                        Text(
                            "Komut yanıtı, aracın uyandığını veya klimanın çalıştığını tek başına kanıtlamaz. Bu doğrudan bağlantıda derin uykudaki aracı uyandıran bir mekanizma yoktur. Durumu birkaç dakika sonra yeniden sorgulayın; başarısız veya belirsiz komutlar otomatik tekrarlanmaz.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        state.climateMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                    }
                }

                if (state.loading && !state.connected) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator()
                        Text("Trumore ile güvenli bağlantı kuruluyor…")
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text("Sürüm 0.4.2 • Resmî TOGG uygulaması değildir.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private val TIME_ZONE_OPTIONS = listOf(
    "Cihazın saat dilimi" to "",
    "Türkiye – İstanbul" to "Europe/Istanbul",
    "Birleşik Krallık – Londra" to "Europe/London",
    "Almanya – Berlin" to "Europe/Berlin",
    "Fransa – Paris" to "Europe/Paris",
    "Yunanistan – Atina" to "Europe/Athens",
    "Rusya – Moskova" to "Europe/Moscow",
    "BAE – Dubai" to "Asia/Dubai",
    "Suudi Arabistan – Riyad" to "Asia/Riyadh",
    "Hindistan – Kolkata" to "Asia/Kolkata",
    "Çin – Şanghay" to "Asia/Shanghai",
    "Japonya – Tokyo" to "Asia/Tokyo",
    "Güney Kore – Seul" to "Asia/Seoul",
    "Singapur" to "Asia/Singapore",
    "Avustralya – Sidney" to "Australia/Sydney",
    "ABD – New York" to "America/New_York",
    "ABD – Chicago" to "America/Chicago",
    "ABD – Denver" to "America/Denver",
    "ABD – Los Angeles" to "America/Los_Angeles",
    "Kanada – Toronto" to "America/Toronto",
    "Brezilya – São Paulo" to "America/Sao_Paulo"
)

private fun formatTimestamp(raw: String, selectedZoneId: String): String {
    val instant = runCatching { Instant.parse(raw) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC) }.getOrNull()
        ?: raw.toLongOrNull()?.let { value ->
            runCatching { Instant.ofEpochMilli(if (value < 10_000_000_000L) value * 1000 else value) }.getOrNull()
        }
        ?: return raw
    val zone = runCatching {
        if (selectedZoneId.isBlank()) ZoneId.systemDefault() else ZoneId.of(selectedZoneId)
    }.getOrDefault(ZoneId.systemDefault())
    return DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", Locale("tr", "TR"))
        .withZone(zone).format(instant)
}
