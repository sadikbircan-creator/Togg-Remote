package com.sadikbircan.toggremote

import android.content.Context
import io.grpc.CallOptions
import io.grpc.ClientInterceptors
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

data class ClimateStatus(val active: Boolean, val targetCelsius: Float?)

class TrumoreClimate(
    context: Context,
    private val accessToken: String
) {
    companion object {
        private const val HOST = "tva-api.togg.cloud"
        private const val PORT = 9443
        private const val SERVICE = "tr.com.togg.tva.remotecontrol.gRpcRemoteControlService"
        private const val APP_VERSION = "2.1.28"
        private const val APP_BUILD = "667"
        private const val MIN_COMMAND_GAP_MS = 90_000L
        private const val FAILED_RETRY_GAP_MS = 600_000L
        private const val GUARD_PREFS = "climate_command_guard"

        private val commandLock = Any()

        private val byteArrayMarshaller = object : MethodDescriptor.Marshaller<ByteArray> {
            override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
            override fun parse(stream: InputStream): ByteArray = stream.readBytes()
        }

        private val statusMethod = MethodDescriptor.newBuilder<ByteArray, ByteArray>()
            .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "GetClimateControlStatus"))
            .setRequestMarshaller(byteArrayMarshaller)
            .setResponseMarshaller(byteArrayMarshaller)
            .build()

        private val commandMethod = MethodDescriptor.newBuilder<ByteArray, ByteArray>()
            .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "SendClimateControlCommand"))
            .setRequestMarshaller(byteArrayMarshaller)
            .setResponseMarshaller(byteArrayMarshaller)
            .build()
    }

    private val guardPreferences = context.applicationContext.getSharedPreferences(
        GUARD_PREFS,
        Context.MODE_PRIVATE
    )

    fun getStatus(vin: String): ClimateStatus {
        // Field 2 enables the status-watch stream, matching the current reference client.
        val request = lengthDelimitedField(1, vin.toByteArray()) + varintField(2, 1)
        val channel = OkHttpChannelBuilder.forAddress(HOST, PORT).useTransportSecurity().build()
        try {
            val authenticatedChannel = ClientInterceptors.intercept(
                channel, MetadataUtils.newAttachHeadersInterceptor(metadata())
            )
            val call = authenticatedChannel.newCall(statusMethod, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS))
            val iterator = ClientCalls.blockingServerStreamingCall(call, request)
            if (!iterator.hasNext()) throw IllegalStateException("Araç klima durumu yanıt vermedi.")
            return parseStatus(iterator.next())
        } finally {
            channel.shutdownNow()
        }
    }

    fun setClimate(vin: String, enabled: Boolean, targetCelsius: Float = 22f) {
        require(targetCelsius in 16f..28f) { "Uzaktan klima hedef sıcaklığı 16–28 °C arasında olmalı." }
        reserveCommandSlot(vin)

        val command = varintField(1, if (enabled) 1 else 0) +
            fixed32Field(2, targetCelsius)
        val request = lengthDelimitedField(1, vin.toByteArray()) +
            lengthDelimitedField(2, command)

        val channel = OkHttpChannelBuilder.forAddress(HOST, PORT).useTransportSecurity().build()
        var finalState: String? = null
        try {
            val authenticatedChannel = ClientInterceptors.intercept(
                channel, MetadataUtils.newAttachHeadersInterceptor(metadata())
            )
            val call = authenticatedChannel.newCall(commandMethod, callOptions())
            val iterator = ClientCalls.blockingServerStreamingCall(call, request)
            // The gateway first emits PENDING/IN-PROGRESS and only later the
            // final result. Consume the entire stream; cancelling early aborts it.
            while (iterator.hasNext()) {
                val message = iterator.next()
                parseCommandState(message)?.let { finalState = it }
            }
        } catch (error: StatusRuntimeException) {
            // The Trumore gateway can terminate its HTTP/2 stream without gRPC
            // trailers after sending the terminal command message. grpc-java
            // reports that protocol-level close as INTERNAL (unexpected EOS).
            // Treat it as the end of the stream only when we already received
            // an authoritative terminal state; never infer success from PENDING.
            val terminalState = finalState?.uppercase()
            val terminalEos = error.status.code == Status.Code.INTERNAL &&
                terminalState in setOf("COMPLETED", "FAILED")
            val ambiguousTransportClose = error.status.code in setOf(
                Status.Code.INTERNAL,
                Status.Code.UNKNOWN,
                Status.Code.DEADLINE_EXCEEDED,
                Status.Code.UNAVAILABLE
            )
            if (!terminalEos && !ambiguousTransportClose) throw error
        } finally {
            channel.shutdownNow()
        }

        when (finalState?.uppercase()) {
            "COMPLETED" -> clearFailureCooldown(vin)
            "FAILED" -> {
                markFailureCooldown(vin)
                throw IllegalStateException(
                    "Trumore komutu aldı ancak araç klima işlemini reddetti. Önceki komutun ardından yaklaşık 10 dakika beklemek gerekebilir. Araç derin uykudaysa bu bağlantı onu uyandıramayabilir. Komut otomatik tekrarlanmadı."
                )
            }
            else -> {
                // The command may have reached the vehicle even though its final
                // state was not received. Block an immediate duplicate command.
                markFailureCooldown(vin)
                throw IllegalStateException(
                    "Klima komutunun kesin sonucu alınamadı. Yinelenen komut göndermemek için yaklaşık 10 dakika bekleyin ve önce araç durumunu sorgulayın."
                )
            }
        }
    }

    private fun reserveCommandSlot(vin: String) {
        synchronized(commandLock) {
            val key = preferenceKey(vin)
            val now = System.currentTimeMillis()
            val failedAt = guardPreferences.getLong("failed_$key", 0L)
            if (failedAt > 0L) {
                val elapsed = (now - failedAt).coerceAtLeast(0L)
                if (elapsed < FAILED_RETRY_GAP_MS) {
                    val remaining = (FAILED_RETRY_GAP_MS - elapsed + 999) / 1000
                    throw IllegalStateException(
                        "Önceki klima komutu başarısız veya sonucu belirsiz. Güvenlik için tekrar denemeden önce yaklaşık $remaining saniye bekleyin."
                    )
                }
            }

            val lastCommandAt = guardPreferences.getLong("command_$key", 0L)
            if (lastCommandAt > 0L) {
                val elapsed = (now - lastCommandAt).coerceAtLeast(0L)
                if (elapsed < MIN_COMMAND_GAP_MS) {
                    val remaining = (MIN_COMMAND_GAP_MS - elapsed + 999) / 1000
                    throw IllegalStateException(
                        "Güvenlik için yeni klima komutu göndermeden önce $remaining saniye bekleyin."
                    )
                }
            }

            // Persist before network I/O so process death cannot erase the guard.
            val saved = guardPreferences.edit().putLong("command_$key", now).commit()
            if (!saved) {
                throw IllegalStateException("Klima komut güvenlik süresi kaydedilemedi; komut gönderilmedi.")
            }
        }
    }

    private fun markFailureCooldown(vin: String) {
        val saved = guardPreferences.edit()
            .putLong("failed_${preferenceKey(vin)}", System.currentTimeMillis())
            .commit()
        if (!saved) {
            throw IllegalStateException("Komut sonucu belirsiz. Tekrar denemeden önce en az 10 dakika bekleyin.")
        }
    }

    private fun clearFailureCooldown(vin: String) {
        guardPreferences.edit().remove("failed_${preferenceKey(vin)}").apply()
    }

    private fun preferenceKey(vin: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(vin.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun metadata(): Metadata {
        val headers = Metadata()
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $accessToken")
        headers.put(Metadata.Key.of("x-app-version", Metadata.ASCII_STRING_MARSHALLER), APP_VERSION)
        headers.put(Metadata.Key.of("x-app-build-number", Metadata.ASCII_STRING_MARSHALLER), APP_BUILD)
        headers.put(Metadata.Key.of("x-app-platform", Metadata.ASCII_STRING_MARSHALLER), "android")
        headers.put(Metadata.Key.of("x-device-id", Metadata.ASCII_STRING_MARSHALLER), deviceId())
        return headers
    }

    private fun callOptions(): CallOptions = CallOptions.DEFAULT.withDeadlineAfter(100, TimeUnit.SECONDS)

    private fun deviceId(): String {
        return try {
            val payload = accessToken.split(".").getOrNull(1) ?: return "android"
            val json = JSONObject(String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8))
            json.optString("sub").ifBlank { "android" }
        } catch (_: Exception) {
            "android"
        }
    }

    private fun parseStatus(message: ByteArray): ClimateStatus {
        val outer = parseFields(message).firstOrNull { it.number == 1 && it.wireType == 2 }?.bytes
            ?: throw IllegalStateException("Klima durum yanıtı tanınmadı.")
        var active = false
        var target: Float? = null
        parseFields(outer).forEach { field ->
            when {
                field.number == 1 && field.wireType == 0 -> active = field.varint != 0L
                field.number == 2 && field.wireType == 2 -> {
                    target = parseFields(field.bytes!!).firstOrNull {
                        it.number == 1 && it.wireType == 5
                    }?.float
                }
            }
        }
        return ClimateStatus(active, target)
    }

    private fun parseCommandState(message: ByteArray): String? =
        parseFields(message).firstOrNull { it.number == 2 && it.wireType == 2 }
            ?.bytes?.toString(Charsets.US_ASCII)

    private data class Field(
        val number: Int,
        val wireType: Int,
        val varint: Long = 0,
        val bytes: ByteArray? = null,
        val float: Float? = null
    )

    private fun parseFields(data: ByteArray): List<Field> {
        val fields = mutableListOf<Field>()
        var index = 0
        while (index < data.size) {
            val (key, afterKey) = readVarint(data, index)
            index = afterKey
            val number = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when (wire) {
                0 -> {
                    val (value, next) = readVarint(data, index)
                    index = next
                    fields += Field(number, wire, varint = value)
                }
                2 -> {
                    val (length, next) = readVarint(data, index)
                    index = next
                    val size = length.toInt()
                    if (size < 0 || index + size > data.size) break
                    fields += Field(number, wire, bytes = data.copyOfRange(index, index + size))
                    index += size
                }
                5 -> {
                    if (index + 4 > data.size) break
                    val value = ByteBuffer.wrap(data, index, 4).order(ByteOrder.LITTLE_ENDIAN).float
                    fields += Field(number, wire, float = value)
                    index += 4
                }
                1 -> {
                    if (index + 8 > data.size) break
                    index += 8
                }
                else -> break
            }
        }
        return fields
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var index = start
        while (index < data.size && shift < 64) {
            val byte = data[index++].toInt() and 0xff
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return value to index
            shift += 7
        }
        throw IllegalArgumentException("Geçersiz Protobuf verisi.")
    }

    private fun lengthDelimitedField(number: Int, value: ByteArray): ByteArray =
        varint((number shl 3) or 2) + varint(value.size) + value

    private fun varintField(number: Int, value: Int): ByteArray =
        varint(number shl 3) + varint(value)

    private fun fixed32Field(number: Int, value: Float): ByteArray {
        val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()
        return varint((number shl 3) or 5) + bytes
    }

    private fun varint(input: Int): ByteArray {
        var value = input
        val output = ByteArrayOutputStream()
        while ((value and 0x7f.inv()) != 0) {
            output.write((value and 0x7f) or 0x80)
            value = value ushr 7
        }
        output.write(value)
        return output.toByteArray()
    }
}
