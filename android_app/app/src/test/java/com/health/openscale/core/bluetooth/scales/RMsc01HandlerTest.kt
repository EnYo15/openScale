/*
 * openScale
 * Copyright (C) 2025 olie.xdev <olie.xdeveloper@googlemail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.health.openscale.core.bluetooth.scales

import com.google.common.truth.Truth.assertThat
import com.health.openscale.core.bluetooth.ScaleCatalog.device
import com.health.openscale.core.bluetooth.data.ScaleMeasurement
import com.health.openscale.core.bluetooth.data.ScaleUser
import com.health.openscale.core.data.GenderType
import com.health.openscale.core.data.MeasurementType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import java.util.UUID

/** Feeds [RMsc01Handler] complete (synthetic) FFB3 results and checks what it publishes. */
class RMsc01HandlerTest {

    // 0.1 ohm: right arm, left leg, right leg, trunk, then 100 kHz: left arm, right arm, left leg, right leg.
    // The 100/20 kHz ratio is 0.9, so the left arm is estimated at 200 ohm: 200 + 15 + 220 = 435 ohm.
    private val impedance = listOf(2000, 2200, 2200, 150, 1800, 1800, 1980, 1980)

    @Test
    fun `publishes weight and body composition for a man`() {
        val link = connect(GenderType.MALE)
        link.sendResult(msgId = 1, grams = 80_000, impedance)

        val m = link.saved.single()
        assertThat(m[MeasurementType.WEIGHT]!!.value).isWithin(0.001f).of(80f)
        assertThat(m[MeasurementType.IMPEDANCE]!!.value).isWithin(0.01f).of(435f)
        assertThat(m[MeasurementType.BODY_FAT]!!.value).isWithin(0.01f).of(10.92f)
        assertThat(m[MeasurementType.WATER]!!.value).isWithin(0.01f).of(65.16f)
        assertThat(m[MeasurementType.MUSCLE]!!.value).isWithin(0.01f).of(51.34f)
        assertThat(m[MeasurementType.PROTEIN]!!.value).isWithin(0.01f).of(17.81f)
        assertThat(m[MeasurementType.LBM]!!.value).isWithin(0.01f).of(71.27f)
        assertThat(link.disconnects).isEqualTo(1)
    }

    @Test
    fun `uses the women's coefficients for a woman`() {
        val link = connect(GenderType.FEMALE)
        link.sendResult(msgId = 1, grams = 80_000, impedance)

        val m = link.saved.single()
        assertThat(m[MeasurementType.BODY_FAT]!!.value).isWithin(0.01f).of(20.74f)
        assertThat(m[MeasurementType.WATER]!!.value).isWithin(0.01f).of(55.24f)
        assertThat(m[MeasurementType.MUSCLE]!!.value).isWithin(0.01f).of(40.82f)
        assertThat(m[MeasurementType.PROTEIN]!!.value).isWithin(0.01f).of(16.85f)
    }

    @Test
    fun `publishes the weight alone without a usable impedance`() {
        val link = connect(GenderType.MALE)
        link.sendResult(msgId = 1, grams = 80_000, List(8) { 0 })

        val m = link.saved.single()
        assertThat(m[MeasurementType.WEIGHT]!!.value).isWithin(0.001f).of(80f)
        assertThat(m[MeasurementType.BODY_FAT]).isNull()
        assertThat(m[MeasurementType.IMPEDANCE]).isNull()
    }

    @Test
    fun `publishes a repeated message id only once`() {
        val link = connect(GenderType.MALE)
        repeat(2) { link.sendResult(msgId = 7, grams = 80_000, impedance) }

        assertThat(link.saved).hasSize(1)
    }

    private fun connect(gender: GenderType): TestLink {
        val link = TestLink(ScaleUser(bodyHeight = 180f, gender = gender))
        link.handler.select(link.handler.supportFor(device("R-MSC01"))!!)
        link.handler.attach(link, link, link, link, CoroutineScope(Dispatchers.Unconfined))
        link.handler.handleConnected(link.currentUser())
        return link
    }

    private class TestLink(private val user: ScaleUser) :
        ScaleDeviceHandler.Transport, ScaleDeviceHandler.Callbacks,
        ScaleDeviceHandler.DataProvider, ScaleDeviceHandler.DriverSettings {
        val handler = RMsc01Handler()
        val saved = mutableListOf<ScaleMeasurement>()
        var disconnects = 0

        /** The 48-byte result as the scale sends it: three indications of 4 header + 16 payload bytes. */
        fun sendResult(msgId: Int, grams: Int, impedance: List<Int>) {
            val full = ByteArray(48)
            fun putU16(at: Int, value: Int) {
                full[at] = (value shr 8).toByte()
                full[at + 1] = value.toByte()
            }
            putU16(7, grams - 65536 - 10)
            impedance.forEachIndexed { i, value -> putU16(16 + 2 * i, value) }
            for (part in 0..2) {
                val header = byteArrayOf(msgId.toByte(), 0, 0x26, part.toByte())
                handler.handleNotification(FFB3, header + full.copyOfRange(16 * part, 16 * part + 16))
            }
        }

        override fun setNotifyOn(service: UUID, characteristic: UUID) = Unit
        override fun write(service: UUID, characteristic: UUID, payload: ByteArray, withResponse: Boolean) = Unit
        override fun read(service: UUID, characteristic: UUID) = Unit
        override fun disconnect() { disconnects++ }
        override fun hasCharacteristic(service: UUID, characteristic: UUID) = true
        override fun onPublish(measurement: ScaleMeasurement) { saved += measurement.snapshot() }
        override fun onError(resId: Int, t: Throwable?, vararg args: Any) { throw AssertionError(t) }
        override fun resolveString(resId: Int, vararg args: Any) = resId.toString()
        override fun currentUser() = user
        override fun usersForDevice() = listOf(user)
        override fun lastMeasurementFor(userId: Int): ScaleMeasurement? = null
        override fun getInt(key: String, default: Int) = default
        override fun putInt(key: String, value: Int) = Unit
        override fun getString(key: String, default: String?) = default
        override fun putString(key: String, value: String) = Unit
        override fun remove(key: String) = Unit
    }

    private companion object {
        val FFB3: UUID = UUID.fromString("0000ffb3-0000-1000-8000-00805f9b34fb")
    }
}
