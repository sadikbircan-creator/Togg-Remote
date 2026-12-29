package com.sadikbircan.toggremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
    val climateMessage: String? = null
)

class MainActivity : ComponentActivity() {
    private val api = TrumoreApi()
    private lateinit var tokenStore: SecureTokenStore
    private var uiState by mutableStateOf(AppUiState())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tokenStore = SecureTokenStore(this)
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
                onTemperatureChange = { uiState = uiState.copy(climateTemperature = it) }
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
                    TrumoreClimate(token).setClimate(vin, enabled, temperature)
                    api.currentTokens()?.let(tokenStore::save)
                }
                uiState = uiState.copy(
                    climateBusy = false,
                    climateMessage = if (enabled) "Klima başlatma komutu tamamlandı." else "Klima kapatma komutu tamamlandı."
                )
            } catch (error: Exception) {
                uiState = uiState.copy(
                    climateBusy = false,
                    climateMessage = error.message ?: "Klima komutu gönderilemedi."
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
                    val result = TrumoreClimate(token).getStatus(vin)
                    api.currentTokens()?.let(tokenStore::save)
                    result
                }
                uiState = uiState.copy(climateBusy = false, climateStatus = status)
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
    onTemperatureChange: (Float) -> Unit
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
                                Text("Son güncelleme: $it", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Uzaktan klima", fontWeight = FontWeight.SemiBold)
                        Text(
                            state.climateStatus?.let {
                                if (it.active) "Durum: Açık" else "Durum: Kapalı"
                            } ?: "Klima durumu henüz sorgulanmadı.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text("Hedef sıcaklık: ${state.climateTemperature.toInt()} °C")
                        Slider(
                            value = state.climateTemperature,
                            onValueChange = onTemperatureChange,
                            valueRange = 16f..30f,
                            steps = 13,
                            enabled = state.connected && !state.climateBusy
                        )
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
                            "Deneysel özellik: T10X / TruOS 2.2.0 üzerinde gerçek araç doğrulaması henüz yapılmadı. Komutlar otomatik tekrarlanmaz.",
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
                Text("Sürüm 0.2.0 • Resmî TOGG uygulaması değildir.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
