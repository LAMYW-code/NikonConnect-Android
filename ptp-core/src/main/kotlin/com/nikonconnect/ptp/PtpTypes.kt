package com.nikonconnect.ptp

enum class PtpIpPacketType(val value: UInt) {
    INIT_COMMAND_REQUEST(0x00000001u),
    INIT_COMMAND_ACK(0x00000002u),
    INIT_EVENT_REQUEST(0x00000003u),
    INIT_EVENT_ACK(0x00000004u),
    INIT_FAIL(0x00000005u),
    OPERATION_REQUEST(0x00000006u),
    OPERATION_RESPONSE(0x00000007u),
    EVENT(0x00000008u),
    START_DATA(0x00000009u),
    DATA(0x0000000Au),
    CANCEL(0x0000000Bu),
    END_DATA(0x0000000Cu),
    PROBE_REQUEST(0x0000000Du),
    PROBE_RESPONSE(0x0000000Eu);

    companion object {
        fun fromValue(value: UInt): PtpIpPacketType =
            entries.firstOrNull { it.value == value }
                ?: throw PtpProtocolException("未知 PTP/IP 包类型：0x${value.toString(16)}")
    }
}

enum class PtpOperationCode(val value: UShort) {
    GET_DEVICE_INFO(0x1001u),
    OPEN_SESSION(0x1002u),
    CLOSE_SESSION(0x1003u),
    GET_STORAGE_IDS(0x1004u),
    GET_STORAGE_INFO(0x1005u),
    GET_OBJECT_HANDLES(0x1007u),
    GET_OBJECT_INFO(0x1008u),
    GET_OBJECT(0x1009u),
    GET_THUMB(0x100Au),
    INITIATE_CAPTURE(0x100Eu),
    GET_DEVICE_PROP_DESC(0x1014u),
    GET_DEVICE_PROP_VALUE(0x1015u),
    SET_DEVICE_PROP_VALUE(0x1016u),
    NIKON_AF_DRIVE(0x90C1u),
    NIKON_CHANGE_CAMERA_MODE(0x90C2u),
    NIKON_DEVICE_READY(0x90C8u),
    NIKON_START_LIVE_VIEW(0x9201u),
    NIKON_END_LIVE_VIEW(0x9202u),
    NIKON_GET_LIVE_VIEW_IMAGE(0x9203u),
    NIKON_AF_DRIVE_CANCEL(0x9206u),
    NIKON_CAPTURE_TO_CARD(0x9207u),
    GET_PARTIAL_OBJECT(0x101Bu),
    GET_OBJECTS_METADATA(0x9434u),
}

object PtpResponseCode {
    const val OK: UShort = 0x2001u
    const val DEVICE_BUSY: UShort = 0x2019u
    const val NIKON_OUT_OF_FOCUS: UShort = 0xA002u
}

data class PtpIpPacket(
    val type: PtpIpPacketType,
    val payload: ByteArray,
)

data class PtpResponse(
    val code: UShort,
    val transactionId: UInt,
    val parameters: List<UInt>,
)

data class PtpDeviceInfo(
    val manufacturer: String?,
    val model: String?,
    val deviceVersion: String?,
    val serialNumber: String?,
    val operationsSupported: Set<UShort>,
    val eventsSupported: Set<UShort> = emptySet(),
    val propertiesSupported: Set<UShort> = emptySet(),
) {
    fun supports(operation: PtpOperationCode): Boolean = operation.value in operationsSupported
}

data class PtpInitCommandAck(
    val connectionNumber: UInt,
    val responderFriendlyName: String,
    val protocolVersion: UInt,
)

open class PtpProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

class PtpCameraResponseException(val responseCode: UShort) : PtpProtocolException(
    when (responseCode.toInt()) {
        0x2019 -> "相机忙，请等待写卡或对焦完成后重试。"
        0x200F -> "相机不允许修改，请检查曝光模式和实体拨盘。"
        0x201C -> "相机拒绝了参数值，请刷新参数后重试。"
        0xA002 -> "未合焦，请重新对焦后再试。"
        else -> "相机返回错误：0x${responseCode.toString(16)}"
    },
)
