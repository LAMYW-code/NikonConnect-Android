package com.nikonconnect.ptp

import kotlin.test.*

@OptIn(ExperimentalUnsignedTypes::class)
class RemoteControlTest {
    private fun ptpString(value: String) = byteArrayOf((value.length + 1).toByte()) +
        value.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)

    private fun ushortArray(vararg values: UShort): ByteArray = PtpWriter().writeUInt(values.size.toUInt())
        .apply { values.forEach(::writeUShort) }.toByteArray()

    private fun descriptor(property: ExposureProperty, type: Int, writable: Boolean,
        current: Long, choices: List<Long>): ByteArray = PtpWriter()
        .writeUShort(property.code).writeUShort(type.toUShort()).writeBytes(byteArrayOf((if (writable) 1 else 0).toByte()))
        .writeBytes(encodeScalar(type, current)).writeBytes(encodeScalar(type, current))
        .writeBytes(byteArrayOf(2)).writeUShort(choices.size.toUShort())
        .apply { choices.forEach { writeBytes(encodeScalar(type, it)) } }.toByteArray()

    @Test fun parsesWritableIsoAndRejectsOutOfListValues() {
        val prop = parseRemoteProperty(ExposureProperty.ISO, descriptor(ExposureProperty.ISO, 4, true, 100, listOf(100, 200, 400)))
        assertEquals(100L, prop.current)
        assertContentEquals(byteArrayOf(-112, 1), prop.encode(400))
        assertFailsWith<IllegalArgumentException> { prop.encode(125) }
    }

    @Test fun parsesAndDisablesSupportedNikonAutoIsoProperties() {
        NIKON_AUTO_ISO_PROPERTY_CODES.forEach { code ->
            val payload = PtpWriter()
                .writeUShort(code).writeUShort(2u.toUShort()).writeBytes(byteArrayOf(1))
                .writeBytes(byteArrayOf(0)).writeBytes(byteArrayOf(1))
                .writeBytes(byteArrayOf(2)).writeUShort(2u.toUShort())
                .writeBytes(byteArrayOf(0, 1)).toByteArray()
            val property = parseNikonAutoIsoProperty(code, payload)
            assertTrue(property.enabled)
            assertTrue(property.writable)
            assertContentEquals(byteArrayOf(0), property.encode(enabled = false))
        }
    }

    @Test fun rejectsMismatchedNikonAutoIsoDescriptor() {
        val payload = PtpWriter()
            .writeUShort(0xD054u.toUShort()).writeUShort(2u.toUShort()).writeBytes(byteArrayOf(1))
            .writeBytes(byteArrayOf(0)).writeBytes(byteArrayOf(1)).writeBytes(byteArrayOf(0))
            .toByteArray()
        assertFailsWith<PtpProtocolException> {
            parseNikonAutoIsoProperty(0xD16Au.toUShort(), payload)
        }
    }

    @Test fun preservesSignedCompensation() {
        val prop = parseRemoteProperty(ExposureProperty.COMPENSATION,
            descriptor(ExposureProperty.COMPENSATION, 3, true, -1000, listOf(-1000, 0, 1000)))
        assertEquals(-1000L, prop.current)
        assertEquals("-1.0 EV", prop.property.format(prop.current))
        assertContentEquals(byteArrayOf(24, -4), prop.encode(-1000))
    }

    @Test fun readOnlyCannotBeWritten() {
        val prop = parseRemoteProperty(ExposureProperty.APERTURE,
            descriptor(ExposureProperty.APERTURE, 4, false, 280, listOf(280, 400)))
        assertFailsWith<IllegalArgumentException> { prop.encode(400) }
    }

    @Test fun rejectsTruncationAndMismatchedDescriptor() {
        val bytes = descriptor(ExposureProperty.ISO, 4, true, 100, listOf(100, 200))
        assertFailsWith<PtpProtocolException> { parseRemoteProperty(ExposureProperty.ISO, bytes.dropLast(1).toByteArray()) }
        assertFailsWith<PtpProtocolException> { parseRemoteProperty(ExposureProperty.SHUTTER, bytes) }
    }

    @Test fun findsJpegAfterVariablePrefixAndRejectsIncompleteFrame() {
        val jpeg = byteArrayOf(-1, -40, -1, -32, 0, 1, -1, -39)
        assertContentEquals(jpeg, extractLiveViewJpeg(ByteArray(384) + jpeg + ByteArray(16)))
        assertFailsWith<PtpProtocolException> { extractLiveViewJpeg(jpeg.dropLast(2).toByteArray()) }
        assertFailsWith<PtpProtocolException> { extractLiveViewJpeg(byteArrayOf()) }
    }

    @Test fun liveViewRequiresAllThreeOperations() {
        val partial = PtpDeviceInfo("Nikon", "Z f", "1", null, setOf(PtpOperationCode.NIKON_START_LIVE_VIEW.value))
        assertFalse(RemoteCapabilities.from(partial).liveView)
        assertFalse(RemoteCapabilities.from(partial).capture)
        assertTrue(RemoteCapabilities.from(partial.copy(operationsSupported = setOf(PtpOperationCode.INITIATE_CAPTURE.value))).capture)
    }

    @Test fun autofocusCapabilitiesAndResponsesAreExplicit() {
        val info = PtpDeviceInfo("Nikon", "Z fc", "1", null, setOf(
            PtpOperationCode.NIKON_AF_DRIVE.value,
            PtpOperationCode.NIKON_DEVICE_READY.value,
            PtpOperationCode.NIKON_AF_DRIVE_CANCEL.value,
        ))
        val capabilities = RemoteCapabilities.from(info)
        assertTrue(capabilities.autofocus)
        assertTrue(capabilities.autofocusCancel)
        assertEquals(NikonAutofocusResult.WAITING, autofocusStartResult(PtpResponseCode.OK, true))
        assertEquals(NikonAutofocusResult.UNCONFIRMED, autofocusStartResult(PtpResponseCode.OK, false))
        assertEquals(NikonAutofocusResult.WAITING, autofocusReadyResult(PtpResponseCode.DEVICE_BUSY))
        assertEquals(NikonAutofocusResult.FOCUSED, autofocusReadyResult(PtpResponseCode.OK))
        assertEquals(NikonAutofocusResult.NOT_FOCUSED,
            autofocusReadyResult(PtpResponseCode.NIKON_OUT_OF_FOCUS))
        assertFailsWith<PtpCameraResponseException> { autofocusReadyResult(0x2005u) }
    }

    @Test fun scalarOverflowIsRejected() {
        assertFailsWith<IllegalArgumentException> { encodeScalar(4, -1) }
        assertFailsWith<IllegalArgumentException> { encodeScalar(3, 32768) }
        assertContentEquals(byteArrayOf(-1, -1, -1, -1), encodeScalar(6, 0xFFFFFFFF))
    }

    @Test fun burstModeIsRejectedBeforeShutter() {
        fun mode(value: UShort) = PtpWriter().writeUShort(0x5013u.toUShort()).writeUShort(4u.toUShort())
            .writeBytes(byteArrayOf(0)).writeUShort(1u.toUShort()).writeUShort(value).toByteArray()
        requireSingleCaptureMode(mode(1u))
        assertFailsWith<IllegalStateException> { requireSingleCaptureMode(mode(2u)) }
    }

    @Test fun outboundPropertyTransactionHasDataOutPhase() {
        val encoded = PtpIpCodec.encodeOperationRequest(PtpOperationCode.SET_DEVICE_PROP_VALUE, 42u,
            listOf(0x500Fu), dataPhase = 2u)
        val reader = PtpReader(encoded.drop(8).toByteArray())
        assertEquals(2u, reader.readUInt())
        assertEquals(0x1016.toUShort(), reader.readUShort())
        assertEquals(42u, reader.readUInt())
        assertEquals(0x500Fu, reader.readUInt())
    }

    @Test fun deviceInfoRetainsEventAndPropertyCapabilities() {
        val payload = PtpWriter()
            .writeUShort(100u.toUShort()).writeUInt(10u).writeUShort(100u.toUShort())
            .writeBytes(ptpString("nikon.org/PTP/IP"))
            .writeUShort(0u.toUShort())
            .writeBytes(ushortArray(PtpOperationCode.NIKON_START_LIVE_VIEW.value))
            .writeBytes(ushortArray(0x4002u.toUShort()))
            .writeBytes(ushortArray(ExposureProperty.ISO.code))
            .writeBytes(ushortArray()).writeBytes(ushortArray())
            .writeBytes(ptpString("Nikon Corporation")).writeBytes(ptpString("Z f"))
            .writeBytes(ptpString("1.00")).writeBytes(ptpString("hidden"))
            .toByteArray()
        val info = PtpIpCodec.parseDeviceInfo(payload)
        assertEquals(setOf(PtpOperationCode.NIKON_START_LIVE_VIEW.value), info.operationsSupported)
        assertEquals(setOf(0x4002u.toUShort()), info.eventsSupported)
        assertEquals(setOf(ExposureProperty.ISO.code), info.propertiesSupported)
    }
}
