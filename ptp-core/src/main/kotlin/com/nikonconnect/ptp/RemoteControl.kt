package com.nikonconnect.ptp

import java.util.Locale

data class RemoteCapabilities(
    val capture: Boolean,
    val liveView: Boolean,
    val autofocus: Boolean,
    val autofocusCancel: Boolean = false,
) {
    companion object {
        fun from(info: PtpDeviceInfo) = RemoteCapabilities(
            info.supports(PtpOperationCode.NIKON_CAPTURE_TO_CARD) || info.supports(PtpOperationCode.INITIATE_CAPTURE),
            listOf(PtpOperationCode.NIKON_START_LIVE_VIEW, PtpOperationCode.NIKON_END_LIVE_VIEW,
                PtpOperationCode.NIKON_GET_LIVE_VIEW_IMAGE).all(info::supports),
            info.supports(PtpOperationCode.NIKON_AF_DRIVE),
            info.supports(PtpOperationCode.NIKON_AF_DRIVE_CANCEL),
        )
    }
}

enum class NikonAutofocusResult { WAITING, FOCUSED, NOT_FOCUSED, UNCONFIRMED }

fun autofocusStartResult(responseCode: UShort, deviceReadySupported: Boolean): NikonAutofocusResult =
    when (responseCode) {
        PtpResponseCode.OK -> if (deviceReadySupported) NikonAutofocusResult.WAITING else NikonAutofocusResult.UNCONFIRMED
        PtpResponseCode.NIKON_OUT_OF_FOCUS -> NikonAutofocusResult.NOT_FOCUSED
        else -> throw PtpCameraResponseException(responseCode)
    }

fun autofocusReadyResult(responseCode: UShort): NikonAutofocusResult = when (responseCode) {
    PtpResponseCode.OK -> NikonAutofocusResult.FOCUSED
    PtpResponseCode.DEVICE_BUSY -> NikonAutofocusResult.WAITING
    PtpResponseCode.NIKON_OUT_OF_FOCUS -> NikonAutofocusResult.NOT_FOCUSED
    else -> throw PtpCameraResponseException(responseCode)
}

enum class ExposureProperty(val code: UShort, val label: String) {
    ISO(0x500Fu, "ISO"), SHUTTER(0x500Du, "快门"), APERTURE(0x5007u, "光圈"),
    COMPENSATION(0x5010u, "曝光补偿"), WHITE_BALANCE(0x5005u, "白平衡");

    fun format(value: Long): String = when (this) {
        ISO -> if (value == 65535L) "自动" else value.toString()
        SHUTTER -> when {
            value == 0xFFFFFFFFL -> "B 门"
            value <= 0 -> value.toString()
            value < 10000 -> "1/${kotlin.math.round(10000.0 / value).toInt()} s"
            else -> String.format(Locale.ROOT, "%.1f s", value / 10000.0)
        }
        APERTURE -> String.format(Locale.ROOT, "f/%.1f", value / 100.0)
        COMPENSATION -> String.format(Locale.ROOT, "%+.1f EV", value / 1000.0)
        WHITE_BALANCE -> mapOf(1L to "手动", 2L to "自动", 3L to "自动单次", 4L to "日光",
            5L to "荧光灯", 6L to "白炽灯", 7L to "闪光灯")[value] ?: "模式 $value"
    }
}

data class RemoteProperty(
    val property: ExposureProperty, val type: Int, val writable: Boolean,
    val current: Long, val choices: List<Long>,
) {
    fun encode(value: Long): ByteArray {
        require(writable && value in choices) { "相机未允许此参数值，请刷新参数。" }
        return encodeScalar(type, value)
    }
}

val NIKON_AUTO_ISO_PROPERTY_CODES = listOf(0xD16Au.toUShort(), 0xD054u.toUShort())

data class NikonAutoIsoProperty(
    val code: UShort,
    val type: Int,
    val writable: Boolean,
    val current: Long,
    val choices: List<Long>,
) {
    val enabled: Boolean get() = current != 0L

    fun encode(enabled: Boolean): ByteArray {
        val value = if (enabled) 1L else 0L
        require(writable) { "相机未允许修改自动 ISO，请在机身菜单中关闭。" }
        require(choices.isEmpty() || value in choices) { "相机未允许当前自动 ISO 设置。" }
        return encodeScalar(type, value)
    }
}

fun requireSingleCaptureMode(payload: ByteArray) {
    val reader = PtpReader(payload)
    if (reader.readUShort().toInt() != 0x5013 || reader.readUShort().toInt() != 4) {
        throw PtpProtocolException("无法确认单张拍摄模式，请在机身设置后重试。")
    }
    reader.readUByte()
    reader.readUShort()
    check(reader.readUShort().toInt() == 1) { "请先在相机上切换为单张拍摄模式。" }
}

private fun PtpReader.scalar(type: Int): Long = when (type) {
    1 -> readUByte().toByte().toLong()
    2 -> readUByte().toLong()
    3 -> readUShort().toShort().toLong()
    4 -> readUShort().toLong()
    5 -> readUInt().toInt().toLong()
    6 -> readUInt().toLong()
    else -> throw PtpProtocolException("暂不支持的参数数据类型：$type")
}

fun encodeScalar(type: Int, value: Long): ByteArray {
    val bytes = when (type) { 1, 2 -> 1; 3, 4 -> 2; 5, 6 -> 4; else -> error("Unsupported scalar") }
    val signed = type % 2 == 1
    val min = if (signed) -(1L shl (bytes * 8 - 1)) else 0L
    val max = if (signed) (1L shl (bytes * 8 - 1)) - 1 else (1L shl (bytes * 8)) - 1
    require(value in min..max) { "参数超出数据类型范围" }
    return ByteArray(bytes) { (value shr (it * 8)).toByte() }
}

fun parseRemoteProperty(property: ExposureProperty, payload: ByteArray): RemoteProperty {
    val descriptor = parseScalarProperty(property.code, payload)
    return RemoteProperty(property, descriptor.type, descriptor.writable, descriptor.current, descriptor.choices)
}

fun parseNikonAutoIsoProperty(code: UShort, payload: ByteArray): NikonAutoIsoProperty {
    require(code in NIKON_AUTO_ISO_PROPERTY_CODES) { "未知的 Nikon 自动 ISO 属性" }
    val descriptor = parseScalarProperty(code, payload)
    return NikonAutoIsoProperty(code, descriptor.type, descriptor.writable, descriptor.current, descriptor.choices)
}

private data class ScalarProperty(
    val type: Int,
    val writable: Boolean,
    val current: Long,
    val choices: List<Long>,
)

private fun parseScalarProperty(expectedCode: UShort, payload: ByteArray): ScalarProperty {
    val reader = PtpReader(payload)
    if (reader.readUShort() != expectedCode) throw PtpProtocolException("参数描述代码不匹配")
    val type = reader.readUShort().toInt()
    val writable = reader.readUByte().toInt() == 1
    reader.scalar(type) // factory default
    val current = reader.scalar(type)
    val choices = when (reader.readUByte().toInt()) {
        0 -> emptyList()
        1 -> {
            val min = reader.scalar(type)
            val max = reader.scalar(type)
            val step = reader.scalar(type)
            if (step <= 0 || max < min) throw PtpProtocolException("参数范围无效")
            val count = (max - min) / step + 1
            if (count > 512) emptyList() else List(count.toInt()) { min + it * step }
        }
        2 -> {
            val count = reader.readUShort().toInt()
            if (count > 4096) throw PtpProtocolException("参数枚举过大")
            List(count) { reader.scalar(type) }.distinct()
        }
        else -> throw PtpProtocolException("未知参数范围格式")
    }
    return ScalarProperty(type, writable, current, choices)
}

/** Nikon frames have a model-dependent metadata prefix; locate the JPEG, not a fixed offset. */
fun extractLiveViewJpeg(payload: ByteArray): ByteArray {
    if (payload.size > 8 * 1024 * 1024) throw PtpProtocolException("取景帧过大")
    val start = (0 until (payload.size - 2).coerceAtLeast(0)).firstOrNull {
        payload[it] == 0xFF.toByte() && payload[it + 1] == 0xD8.toByte() && payload[it + 2] == 0xFF.toByte()
    } ?: throw PtpProtocolException("取景帧没有 JPEG 图像")
    val end = (payload.size - 2 downTo start + 2).firstOrNull {
        payload[it] == 0xFF.toByte() && payload[it + 1] == 0xD9.toByte()
    } ?: throw PtpProtocolException("取景帧不完整")
    return payload.copyOfRange(start, end + 2)
}
