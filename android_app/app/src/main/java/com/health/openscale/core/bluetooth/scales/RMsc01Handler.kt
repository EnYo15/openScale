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

import com.health.openscale.core.bluetooth.data.ScaleMeasurement
import com.health.openscale.core.bluetooth.data.ScaleUser
import com.health.openscale.core.bluetooth.libs.RenphoBodyComposition
import com.health.openscale.core.data.MeasurementType
import com.health.openscale.core.data.Kcal
import com.health.openscale.core.data.Kg
import com.health.openscale.core.data.Ohm
import com.health.openscale.core.data.Percent
import com.health.openscale.core.service.ScannedDeviceInfo
import java.util.UUID

/**
 * Handler for the RENPHO MorphoScan R-MSC01 body composition scale.
 *
 * Reverse-engineered from a real BLE capture (btsnoop_hci.log) of the
 * official "Morpho Scan" app talking to the scale. See inline notes for
 * confidence level of each part - this is a first working draft, not a
 * fully verified implementation.
 *
 * ---------------------------------------------------------------------
 * CONFIRMED (validated against 5 real measurements, incl. weights:
 * 94.95 kg / 95.00 kg / 102.5 kg / 103.7 kg / ~95.06 kg):
 *   - GATT layout (service 0xFFB0, chars FFB1-FFB5)
 *   - Final-result framing (3 indication fragments -> 48-byte payload)
 *   - Weight decoding formula (accurate to +/- a few grams; the
 *     +65536 offset is now applied unconditionally - see parseWeightKg)
 *   - Segmental bio-impedance BYTE ORDER (which of the 8 raw uint16 fields
 *     corresponds to which CSV column/half - 6 of 8 matched the app's own
 *     CSV export EXACTLY, the other 2 closely - see
 *     parseSegmentalImpedance). Verified via TWO independent SAME-SESSION
 *     comparisons (95.00 kg and 102.5 kg weigh-ins from one btsnoop
 *     capture, matched against their own CSV rows from the same
 *     session/export - see docs/rmsc01-verification/), which is a much
 *     stronger check than the earlier cross-session guess this replaces:
 *     same-session means no drift from a different stance/hydration
 *     between the capture and the CSV it's checked against.
 *   - What the 8 fields physically ARE: RENPHO's own product documentation
 *     confirms the R-MSC01 uses DF-BIA (Dual-Frequency Bioelectrical
 *     Impedance Analysis) at 20kHz and 100kHz - low frequency can't cross
 *     cell membranes (extracellular fluid only, higher resistance), high
 *     frequency does (extra+intracellular, lower resistance). That is the
 *     classical clinical R0/R-infinity pair (Cole-Cole model), and it
 *     matches our data exactly: each segment's two CSV numbers differ by
 *     a fairly constant ~12-14%, consistent with published R0/R-infinity
 *     ratios, and NOT with real bioimpedance reactance (Xc), which would
 *     be much smaller relative to R and would never produce the
 *     physiologically-impossible ~35-41 degree phase angle a genuine-Xc
 *     assumption gave when tested (see BODY COMPOSITION ESTIMATE below).
 *     So RIGHT_ARM_R/TRUNK_R/RIGHT_LEG_R/LEFT_LEG_R are each segment's
 *     20kHz (low-frequency) resistance, and RIGHT_ARM_R_HF/LEFT_ARM_R_HF/
 *     RIGHT_LEG_R_HF/LEFT_LEG_R_HF (formerly named *_XC - renamed once
 *     this was confirmed) are the matching 100kHz (high-frequency)
 *     resistance - a second, genuine, per-segment resistance reading,
 *     not reactance.
 *
 * NOT YET CONFIRMED / TODO:
 *   - The handshake writes to FFB1/FFB5 are replayed verbatim from a
 *     captured session, each prefixed with a [2-byte round/seq][1-byte
 *     type] header the writes below already include. Confirmed live
 *     (2026-09-12) that this header actually matters: without it the
 *     scale still measures and transmits fine, but silently degrades -
 *     its trailer bytes come back as an 0xFFFFFFFF "not computed"
 *     sentinel and its own on-device display shows weight only, exactly
 *     like the official app never connected. With the header included,
 *     the trailer carries real data again and the display shows the
 *     full breakdown. Still only tested against ONE phone/scale pair -
 *     if the scale expects something derived from its own address or a
 *     nonce rather than a fixed replay, this may need adjusting for
 *     other units.
 *   - Weight formula was derived only from weights in the ~95-104 kg
 *     range (all above the observed 65.536 kg wraparound point, which
 *     is now always added - see parseWeightKg). Behavior for users
 *     below ~65.536 kg is still unverified.
 *   - Segmental impedance field order is now backed by two same-session
 *     matches (see CONFIRMED above / parseSegmentalImpedance), but still
 *     from a SINGLE device/person across one capture file - a third
 *     sample from a different unit or body type would further rule out
 *     coincidence. 2 of the 8 fields (TRUNK_R, RIGHT_LEG_R_HF) are close
 *     but not exact in both samples (consistently a few ohm LOW vs the
 *     CSV, not random noise - see parseSegmentalImpedance), and 2 CSV
 *     sub-fields (Left Arm's 20kHz R, Trunk's 100kHz R) have no matching
 *     raw field at all - the scale appears to simply not send them. Do
 *     not guess those two from the 8 values that are present... except:
 *   - Left Arm's missing 20kHz R is approximated from its 100kHz
 *     counterpart (LEFT_ARM_R_HF, index 4 - a genuine per-limb reading,
 *     see CONFIRMED above) in estimateLeftArmR, using the 100kHz/20kHz
 *     ratio of the 3 limbs where BOTH are known - the same R-infinity/R0
 *     relationship any dual-frequency BIA device relies on, not a guess
 *     specific to us. Checked against both same-session CSV samples:
 *     95.00 kg gave a 1.5 ohm error (211.2 vs actual 209.7), 102.5 kg
 *     gave a 0.4 ohm error (210.2 vs actual 210.6) - noticeably better
 *     than a naive Left Arm ~= Right Arm symmetry guess (2.6 ohm / 1.2
 *     ohm error on the same two samples). Wired into wholeBodyZ below
 *     (averaged with Right Arm, mirroring the legs). Still only one
 *     person/device though (both samples are the same capture) - the
 *     ~0.87 ratio itself is unverified across body types, which is why
 *     estimateLeftArmR falls back to Right Arm alone if the estimate
 *     looks implausible rather than trusting it unconditionally.
 *
 * BODY COMPOSITION ESTIMATE - one model, all via RenphoBodyComposition:
 *
 *   Fat % / Water % / Muscle % / Bone / Protein % / BMR / LBM: all via
 *   RenphoBodyComposition (android_app/.../libs/RenphoBodyComposition.kt), an
 *   MIT-licensed, independently reverse-engineered approximation of Renpho's own
 *   algorithm (from a DIFFERENT Renpho scale's protocol - github.com/ronnnnnnnnnnnnn/
 *   renpho-escs20m - pulled into openScale upstream for that device, not written by
 *   us; see that object's doc and RenphoES26BBHandler for the same pattern on a
 *   sibling Renpho device). Fat% takes TRUNK_R directly as its "resistance" input;
 *   water/muscle/bone/protein/BMR are themselves the vendor's own linear functions
 *   OF fat% (and bone, for BMR) - not of impedance at all, so LBM here is just
 *   weightKg * (1 - fat%/100), not a separate formula.
 *
 *   Fat%/water% tested (2026-11-04) against all 3 known same-session samples
 *   (95.00/102.52/103.70kg, see CONFIRMED above): predicted fat% within 0.1-0.4
 *   points of the real Renpho app value (21.1/26.1/26.8%), water% within ~0.5-1.0
 *   points - a much closer match than openScale's own StandardImpedanceLib (Sun et
 *   al. / Janssen et al. formulas) ever got for these two.
 *
 *   Muscle%/bone were on StandardImpedanceLib until 2026-12-17: that same 3-sample
 *   check had favored it for muscle/bone specifically (its ~-7.4 points / ~-1.0kg
 *   off vs. RenphoBodyComposition's own fat%-derived formulas' ~+5 points / ~-1.3kg,
 *   on only 3 samples). A far larger 35-day real-world comparison against the
 *   official app (see vergleichsdaten/) then found StandardImpedanceLib's muscle%
 *   consistently ~-7.8 points off and bone ~-1.0kg off - switched everything to
 *   RenphoBodyComposition for one consistent, vendor-faithful chain instead of
 *   mixing two different formula families. The whole-body-equivalent impedance
 *   (avg(RIGHT_ARM_R, estimated Left Arm R) + TRUNK_R + avg(RIGHT_LEG_R, LEFT_LEG_R),
 *   see estimateLeftArmR) is still computed and stored as IMPEDANCE for reference/
 *   trend tracking, but no longer feeds MUSCLE/BONE/BMR/LBM.
 *
 *   Calibration offsets (2026-12-17): the official Renpho/MorphoScan app's own CSV
 *   export turned out to contain the exact per-segment resistance it used for every
 *   historical measurement (the "Bioelectrical impedance" columns, format
 *   "20kHz/100kHz" ohms - see vergleichsdaten/), letting water/muscle/bone/protein%
 *   be checked against 587 real measurements (Dec 2024-2026, ~20kg of weight change)
 *   instead of 3. Feeding each formula the REAL official fat% (isolating its own
 *   error from bodyFatPercent's) found a near-perfectly constant bias: water%
 *   +0.84 (stdev 0.064), muscle% -5.17 (stdev 0.379), bone -1.30kg (stdev 0.031),
 *   protein% +2.14 (stdev 0.129) - predicted minus real, so the correction below is
 *   the negation. BMR (fed bone mass BEFORE that correction, see
 *   BONE_CALIBRATION_OFFSET) was already near-perfect (-0.71 kcal mean) and wasn't
 *   touched; fat% itself wasn't either - its own error grew with distance from the
 *   ~95-105kg range the formula was fit on (1.21 stdev over the full history vs.
 *   0.35 in the current weight range alone), so no single constant fits it.
 *
 *   The 4 100kHz fields (RIGHT_ARM_R_HF/LEFT_ARM_R_HF/RIGHT_LEG_R_HF/LEFT_LEG_R_HF)
 *   aren't used by RenphoBodyComposition either - 3 of them only feed
 *   estimateLeftArmR's ratio, and LEFT_ARM_R_HF only ever appears as that
 *   estimate's input, converted to a 20kHz-equivalent value before use. A
 *   phase-angle metric (atan(Xc/R)) was tried first, built on the wrong assumption
 *   that these were reactance rather than a second frequency's resistance -
 *   reverted after it produced a physiologically-impossible ~35-41 degrees per
 *   segment against real data, which is what led to identifying them as the
 *   100kHz DF-BIA channel instead (see CONFIRMED above).
 * ---------------------------------------------------------------------
 */
class RMsc01Handler : ScaleDeviceHandler() {

    // UUIDs need an instance to call the base class's uuid16() helper, so they
    // live here instead of in the companion object (see RenphoES26BBHandler's
    // `get()` property pattern for the same constraint).
    private val SERVICE_FFB0 = uuid16(0xffb0)
    private val CHAR_FFB1 = uuid16(0xffb1) // WRITE - control/seq
    private val CHAR_FFB2 = uuid16(0xffb2) // NOTIFY - live stream while stabilizing
    private val CHAR_FFB3 = uuid16(0xffb3) // INDICATE - final result (3 fragments)
    private val CHAR_FFB4 = uuid16(0xffb4) // WRITE - handshake
    private val CHAR_FFB5 = uuid16(0xffb5) // WRITE - handshake

    companion object {
        private const val TAG = "RMsc01Handler"

        private val SUPPORT = DeviceSupport(
            // Stored with saved scales and measurements - never rename.
            id = "renpho.r-msc01",
            displayName = "RENPHO MorphoScan R-MSC01",
            capabilities = setOf(
                DeviceCapability.LIVE_WEIGHT_STREAM,
                DeviceCapability.BODY_COMPOSITION
            ),
            implemented = setOf(
                DeviceCapability.LIVE_WEIGHT_STREAM,
                // Body composition is estimated via RenphoBodyComposition
                // (see publishResult) - an approximation of Renpho's own
                // numbers, see class doc.
                DeviceCapability.BODY_COMPOSITION
            ),
            linkMode = LinkMode.CONNECT_GATT
        )

        // Indices into parseSegmentalImpedance's result - see that function's
        // doc for the full mapping, confidence notes and how it was
        // verified (two same-session CSV comparisons). RIGHT_ARM_R/
        // LEFT_LEG_R/RIGHT_LEG_R/LEFT_ARM_R_HF/RIGHT_ARM_R_HF/LEFT_LEG_R_HF
        // matched their CSV counterpart exactly in both samples;
        // TRUNK_R and RIGHT_LEG_R_HF were close but consistently a few ohm
        // low, not exact. Left Arm's 20kHz R and Trunk's 100kHz R have no
        // corresponding raw field at all - the scale doesn't send them
        // (Left Arm's 20kHz R can be approximated from LEFT_ARM_R_HF
        // though - see class doc NOT YET CONFIRMED). The *_R fields are
        // each segment's 20kHz (low-frequency) resistance, the *_R_HF
        // fields its 100kHz (high-frequency) resistance - confirmed via
        // RENPHO's own DF-BIA product spec, see class doc CONFIRMED. Was
        // named *_XC (assumed reactance) until that was checked and
        // found wrong; renamed once the real DF-BIA source was found.
        private const val RIGHT_ARM_R = 0
        private const val LEFT_LEG_R = 1
        private const val RIGHT_LEG_R = 2
        private const val TRUNK_R = 3
        private const val LEFT_ARM_R_HF = 4
        private const val RIGHT_ARM_R_HF = 5
        private const val LEFT_LEG_R_HF = 6
        private const val RIGHT_LEG_R_HF = 7

        // Calibration offsets for RenphoBodyComposition's water%/muscle%/bone/
        // protein% formulas. Found by feeding those formulas the REAL official
        // fat% (isolating their own error from bodyFatPercent's) across 587 real
        // measurements from the official Renpho/MorphoScan app's own CSV export
        // (2026-12-17, see class doc "BODY COMPOSITION ESTIMATE" and
        // vergleichsdaten/ - height 180cm/age 31 assumed, Trunk-Bioelectrical
        // impedance column as ground-truth resistance). Each is the mean
        // (predicted - real) difference, which was a near-constant bias
        // (stdev 0.03-0.38 across 2 years and ~20kg of weight change, NOT a
        // per-measurement fit) - so a fixed additive correction, not a formula
        // change. Fat% itself and BMR were NOT corrected: fat%'s own error grew
        // with distance from the ~95-105kg calibration range (stdev 1.21 over
        // the full history vs. 0.35 in the current weight range alone, so no
        // single constant fits it well), and BMR (fed the UNCORRECTED bone mass
        // below) was already near-perfect (mean -0.71 kcal, see class doc).
        private const val WATER_CALIBRATION_OFFSET = 0.84f
        private const val MUSCLE_CALIBRATION_OFFSET = -5.17f
        private const val BONE_CALIBRATION_OFFSET = 1.30f
        private const val PROTEIN_CALIBRATION_OFFSET = -2.14f

        // Handshake bytes replayed verbatim from the captured session.
        // See class doc: unverified whether these generalize to other units.
        //
        // A btsnoop diff against the official "Morpho Scan" app found every
        // FFB5 write actually carries a 3-byte header openScale wasn't
        // sending: [2-byte round/seq][0x17 "handshake config" type byte],
        // THEN the bytes below (which already start with their own 00/01
        // sub-step marker). Likewise the FFB1 write carries a 2-byte
        // round/seq header before the bytes below. Confirmed live (see
        // class doc) that including this header is what makes the scale
        // treat the connection as a full app session - its own on-device
        // display only shows the full breakdown with it present.
        private val HANDSHAKE_FFB5_STEP1 =
            hexToBytes("000017" + "00be6aa5280e003c01b524909e26ac231c")
        private val HANDSHAKE_FFB5_STEP2 =
            hexToBytes("000017" + "01280f060fcbcc010004")
        private val HANDSHAKE_FFB1_STEP1 =
            hexToBytes("0100" + "0300b0000010")

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
    }

    // Reassembly buffer for the 3-fragment final-result indication on FFB3.
    // Keyed by the 2-byte little-endian message id the scale sends with
    // every fragment.
    private val pendingFragments = HashMap<Int, Array<ByteArray?>>()

    // If the connection is left open, the scale re-sends the same finished
    // result (identical weight/impedance payload) every ~17-27s, each time
    // under a NEW, incremented message id - observed on a real unit via a
    // btsnoop capture: msgId 1/2/3 all carried the same 94.95kg reading,
    // ~26s apart, until the scale disconnected on its own after ~85s. Since
    // the id changes on every repeat, this field only guards against a
    // duplicate delivery of the SAME id (e.g. a stray extra indication);
    // the real defense against the id-incrementing repeats is
    // requestDisconnect() in publishResult() right after the first publish.
    private var lastPublishedMsgId: Int = -1

    override val models = listOf(SUPPORT)

    override fun supportFor(device: ScannedDeviceInfo): DeviceSupport? {
        val name = device.name.uppercase()

        // Primarily targets the R-MSC01. Sibling MorphoScan models (e.g.
        // other R-MSC0x units) MAY share this protocol since they're the
        // same product family, but that is unverified - remove the
        // startsWith("R-MSC0") fallback if it causes false positives.
        if (name == "R-MSC01" || name.startsWith("R-MSC0")) {
            return SUPPORT
        }
        return null
    }

    override fun onConnected(user: ScaleUser) {
        logI("R-MSC01: connected, arming notify/indicate and replaying handshake.")

        pendingFragments.clear()
        lastPublishedMsgId = -1

        // Live weight stream + final result indication.
        setNotifyOn(SERVICE_FFB0, CHAR_FFB2)
        setNotifyOn(SERVICE_FFB0, CHAR_FFB3)

        // Replay the captured handshake sequence. This is what the
        // official app sends before the scale starts a measurement.
        // All three were observed as ATT Write Request (with response),
        // not Write Command, so withResponse = true matches the capture.
        writeTo(SERVICE_FFB0, CHAR_FFB5, HANDSHAKE_FFB5_STEP1, withResponse = true)
        writeTo(SERVICE_FFB0, CHAR_FFB5, HANDSHAKE_FFB5_STEP2, withResponse = true)
        writeTo(SERVICE_FFB0, CHAR_FFB1, HANDSHAKE_FFB1_STEP1, withResponse = true)

        // TODO: RenphoES26BBHandler doesn't call any "waiting for
        // measurement" user-facing message, and no userInfo() usage was
        // confirmed in the current API - check ScaleDeviceHandler's base
        // class for the right call (if any) before re-adding this.
    }

    override fun onNotification(characteristic: UUID, data: ByteArray, user: ScaleUser) {
        when (characteristic) {
            CHAR_FFB2 -> {
                // Live stream while the user stabilizes on the scale.
                // Payload structure not fully decoded yet - useful mainly
                // as a "still measuring" heartbeat for now.
                logD("Live frame: ${data.toHexPreview(data.size)}")
            }
            CHAR_FFB3 -> handleFinalResultFragment(data, user)
            else -> { /* ignore */ }
        }
    }

    /**
     * Each final-result indication on FFB3 has the layout:
     *   [0..1] message id, little-endian (increments once per weigh-in)
     *   [2]    constant marker byte (observed: always 0x26)
     *   [3]    fragment index (0, 1, 2)
     *   [4..]  16 bytes of payload for this fragment
     *
     * Three fragments (index 0,1,2) concatenate to a 48-byte result:
     *   bytes 0-15  : header/status + weight (see parseWeightGrams)
     *   bytes 16-31 : 8x uint16 BE segmental impedance values
     *   bytes 32-47 : trailer, mostly zero-padded + checksum byte
     */
    private fun handleFinalResultFragment(data: ByteArray, user: ScaleUser) {
        if (data.size < 20) {
            logD("FFB3 fragment too short (${data.size} bytes), ignoring.")
            return
        }

        val msgId = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val fragIdx = data[3].toInt() and 0xFF
        val payload = data.copyOfRange(4, 20)

        val fragments = pendingFragments.getOrPut(msgId) { arrayOfNulls(3) }
        if (fragIdx !in 0..2) {
            logD("Unexpected fragment index $fragIdx for msg $msgId, ignoring.")
            return
        }
        fragments[fragIdx] = payload

        if (fragments.all { it != null }) {
            val full = fragments[0]!! + fragments[1]!! + fragments[2]!!
            pendingFragments.remove(msgId)

            // The scale re-sends this same result several times before
            // disconnecting (see lastPublishedMsgId doc) - only the first
            // complete delivery per message id gets published.
            if (msgId == lastPublishedMsgId) {
                logD("Result for msg $msgId already published, ignoring repeat.")
                return
            }
            lastPublishedMsgId = msgId

            publishResult(full, user)
        }
    }

    private fun publishResult(full: ByteArray, user: ScaleUser) {
        if (full.size != 48) {
            logD("Reassembled result has unexpected size ${full.size}, expected 48.")
            return
        }

        val weightKg = parseWeightKg(full)
        val impedance = parseSegmentalImpedance(full)

        logI("R-MSC01 result: weight=$weightKg kg, impedance(raw, 0.1 ohm units)=${impedance.joinToString()}")

        val measurement = ScaleMeasurement()
        measurement[MeasurementType.WEIGHT] = Kg(weightKg)

        // Left Arm's 20kHz R (real per-person, but never present, see
        // parseSegmentalImpedance) approximated from its 100kHz reading -
        // see estimateLeftArmR's doc. null if the estimate isn't plausible,
        // in which case wholeBodyZ below falls back to Right Arm alone.
        val leftArmREstimate = estimateLeftArmR(impedance)
        val armR = if (leftArmREstimate != null) {
            logD("R-MSC01: estimated Left Arm 20kHz R = ${leftArmREstimate / 10.0} ohm")
            (impedance[RIGHT_ARM_R] + leftArmREstimate) / 2.0
        } else {
            logD("R-MSC01: Left Arm R estimate implausible, using Right Arm alone.")
            impedance[RIGHT_ARM_R].toDouble()
        }

        // Derived whole-body-equivalent impedance, fed into openScale's own
        // StandardImpedanceLib (see class doc "BODY COMPOSITION ESTIMATE").
        // Both arms averaged + trunk + both legs averaged - same treatment
        // on both sides now that Left Arm has an estimate to average with
        // Right Arm, mirroring the legs (both directly measured, see
        // parseSegmentalImpedance):
        //   avg(R-Arm(R), L-Arm(R) estimate) + Trunk(R) + avg(R-Leg(R), L-Leg(R))
        val wholeBodyZ =
            (armR + impedance[TRUNK_R] +
                (impedance[RIGHT_LEG_R] + impedance[LEFT_LEG_R]) / 2.0) / 10.0

        val isMale = user.gender.isMale()

        // Body fat % / water % / muscle % / bone / protein / BMR / LBM: ALL via
        // RenphoBodyComposition now (MIT-licensed, reverse-engineered from a
        // *different* Renpho scale's protocol - see that object's doc), not
        // StandardImpedanceLib/wholeBodyZ. Fat% takes TRUNK_R directly as its
        // "resistance" input; water/muscle/bone/protein/BMR are themselves the
        // vendor's own linear functions OF fat% (see RenphoES26BBHandler for the
        // same pattern on a sibling Renpho device) - not of impedance at all, so
        // once fat% is right the rest follows the same chain the official app
        // uses. A 3-sample ground-truth check (2026-11-04) had favored
        // StandardImpedanceLib for muscle/bone (~-7.4 points / ~-1.0kg off vs.
        // RenphoBodyComposition's ~+5 points / ~-1.3kg), but a far larger 35-day
        // real-world comparison against the official app (2026-12-17, see
        // vergleichsdaten/) found StandardImpedanceLib's muscle% consistently
        // ~-7.8 points off and bone ~-1.0kg off - switched to RenphoBodyComposition
        // throughout for a single consistent, vendor-faithful derivation chain.
        // Guard against a corrupt/zero TRUNK_R (division in bodyFatPercent)
        // rather than crash or publish garbage.
        if (impedance[TRUNK_R] > 0) {
            val fatPct = RenphoBodyComposition.bodyFatPercent(
                weightKg = weightKg,
                heightM = (user.bodyHeight / 100.0).toFloat(),
                age = user.age,
                isMale = isMale,
                resistance = impedance[TRUNK_R]
            )
            val waterPct = (RenphoBodyComposition.waterPercent(fatPct, isMale) + WATER_CALIBRATION_OFFSET)
                .coerceIn(20f, 80f)
            val musclePct = (RenphoBodyComposition.skeletalMusclePercent(fatPct, isMale) + MUSCLE_CALIBRATION_OFFSET)
                .coerceIn(0f, 99f)
            // BMR is derived from the UNCALIBRATED bone mass (see
            // BONE_CALIBRATION_OFFSET's doc) - the published BONE value below adds
            // the offset separately, after BMR has already used the raw figure.
            val rawBoneKg = RenphoBodyComposition.boneMass(weightKg, fatPct, isMale)
            val boneKg = (rawBoneKg + BONE_CALIBRATION_OFFSET).coerceIn(0f, 10f)
            val proteinPct = (RenphoBodyComposition.proteinPercent(fatPct, isMale) + PROTEIN_CALIBRATION_OFFSET)
                .coerceIn(0f, 100f)
            val bmr = RenphoBodyComposition.basalMetabolicRate(rawBoneKg, isMale)
            val lbmKg = weightKg * (1f - fatPct / 100f)

            measurement[MeasurementType.BODY_FAT] = Percent(fatPct)
            measurement[MeasurementType.WATER] = Percent(waterPct)
            measurement[MeasurementType.MUSCLE] = Percent(musclePct)
            measurement[MeasurementType.BONE] = Kg(boneKg)
            measurement[MeasurementType.PROTEIN] = Percent(proteinPct)
            measurement[MeasurementType.BMR] = Kcal(bmr.toFloat())
            measurement[MeasurementType.LBM] = Kg(lbmKg)
            measurement[MeasurementType.IMPEDANCE] = Ohm(wholeBodyZ.toFloat())
            logI(
                "R-MSC01 body comp (RenphoBodyComposition, TRUNK_R=${impedance[TRUNK_R]}): " +
                    "fat=$fatPct% water=$waterPct% muscle=$musclePct% bone=${boneKg}kg " +
                    "protein=$proteinPct% bmr=${bmr}kcal lbm=${lbmKg}kg"
            )
        } else {
            logW("R-MSC01: TRUNK_R=${impedance[TRUNK_R]} is not positive, skipping body composition.")
        }

        // Raw per-segment impedance (8 values, 0.1 ohm units) isn't stored
        // as its own device measurement columns yet - the mapping is now
        // same-session verified (see parseSegmentalImpedance) but still
        // only from one device/person, and 2 of the 8 fields aren't exact
        // matches, so committing ble.rmsc01.impedance.* keys now risks
        // locking in slightly-off history columns. The derived wholeBodyZ
        // above uses the 4 20kHz R fields (RIGHT_ARM_R/TRUNK_R/
        // RIGHT_LEG_R/LEFT_LEG_R); the 4 100kHz fields (*_R_HF) aren't
        // used at all - StandardImpedanceLib is single-frequency only. A
        // phase-angle metric (atan(Xc/R)) was tried first assuming these
        // were reactance and reverted: computed per-segment it came out
        // to ~35-41 degrees for every segment against real captured data
        // - physiologically impossible for actual BIA reactance (a
        // healthy adult's is roughly 3-10 degrees). That's what led to
        // checking RENPHO's own product spec, confirming the R-MSC01
        // uses DF-BIA (dual-frequency BIA, 20kHz + 100kHz) - these 4
        // fields are simply a second, real resistance reading at 100kHz,
        // not reactance (see class doc CONFIRMED).

        publish(measurement)

        // The scale doesn't disconnect on its own right after sending the
        // result - a real capture showed it re-sending the identical
        // weight/impedance payload two more times (~17-27s apart, each
        // under a NEW incrementing msgId) before finally hanging up itself
        // after ~85s. Since msgId changes on every repeat, lastPublishedMsgId
        // dedup above can't catch those - only the first delivery is unique.
        // Disconnecting immediately after the first successful publish
        // avoids ever seeing the repeats, rather than trying to dedup them.
        requestDisconnect()
    }

    /**
     * Weight lives in the big-endian uint16 at byte offset 7-8 of the
     * reassembled 48-byte result.
     *
     * Empirically derived formula (validated against 5 real weigh-ins,
     * all in the ~95-104 kg range, accurate to within a few grams):
     *
     *   weight_grams = raw_uint16_be + 65536 + 10
     *
     * The "+65536" was first assumed to be a 16-bit wraparound that only
     * applies once the true weight exceeds ~65.536 kg, with a "land in a
     * plausible 20-300 kg range" fallback deciding whether to add it.
     * That fallback turned out to be unreliable: a raw value can land in
     * the "plausible" 20-300 kg range both with and without the +65536
     * (e.g. raw+10 = 29524 "looks like" a valid 29.5 kg reading on its
     * own, but the real weight was ~95 kg, i.e. raw+65536+10 = 95060).
     * All 5 confirmed measurements needed the +65536, none needed the
     * bare raw value, so it is now applied unconditionally.
     *
     * Still UNVERIFIED below ~65.536 kg true weight, since every
     * confirmed sample so far has been in the ~95-104 kg range - if the
     * device ever sends a bare (non-wrapped) value for lighter users,
     * this will need a real measurement in that range to confirm.
     */
    private fun parseWeightKg(full: ByteArray): Float {
        val raw = ((full[7].toInt() and 0xFF) shl 8) or (full[8].toInt() and 0xFF)
        val grams = raw + 65536 + 10
        return grams / 1000.0f
    }

    /**
     * Bytes 16-31 of the reassembled result as 8x big-endian uint16
     * values, in 0.1 Ohm resolution (matches the app's own CSV export,
     * e.g. a stored value of 2070 == "207.0" Ohm).
     *
     * Index -> segment mapping (see class doc "CONFIRMED" for how this
     * was verified - matched against the app's own CSV export for the
     * SAME weigh-in, in TWO independent samples from one btsnoop capture:
     * 95.00 kg and 102.5 kg. Raw parsing + CSV reading is independently
     * reproducible via docs/rmsc01-verification/verify_impedance_mapping.py
     * and the accompanying capture/CSV in that directory):
     *   [0] Right Arm (R)  - exact match, both samples
     *   [1] Left Leg (R)   - exact match, both samples
     *   [2] Right Leg (R)  - exact match, both samples
     *   [3] Trunk (R)      - close but not exact: raw is consistently a
     *                        few ohm LOWER than the CSV value (95kg: raw
     *                        11.0 vs CSV 12.6 ohm; 102.5kg: raw 14.6 vs
     *                        CSV 15.3 ohm) - a real, repeatable offset,
     *                        not sample noise, cause unknown
     *   [4] Left Arm (100kHz R)  - exact match, both samples
     *   [5] Right Arm (100kHz R) - exact match, both samples
     *   [6] Left Leg (100kHz R)  - exact match, both samples
     *   [7] Right Leg (100kHz R) - close but not exact, same "consistently
     *                        lower" pattern as Trunk R (95kg: raw 180.6
     *                        vs CSV 189.4 ohm; 102.5kg: raw 181.9 vs CSV
     *                        185.5 ohm)
     * Not present in these 8 values in either sample (device doesn't
     * send them - do NOT try to guess them from the 8 values above,
     * except Left Arm's 20kHz R - see class doc NOT YET CONFIRMED for an
     * estimate derived from its 100kHz value instead):
     *   Left Arm (20kHz R), Trunk (100kHz R)
     *
     * These 8 values are all RESISTANCE, not (R, reactance) pairs as
     * first assumed: indices 0-3 are each segment's 20kHz resistance,
     * indices 4-7 the matching 100kHz resistance - confirmed via
     * RENPHO's own product documentation, which states the R-MSC01 uses
     * DF-BIA (Dual-Frequency Bioelectrical Impedance Analysis) at 20kHz
     * and 100kHz (see class doc CONFIRMED for the full reasoning,
     * including how the wrong "Xc" assumption was caught: it produced a
     * physiologically-impossible ~35-41 degree phase angle when tested
     * against real data via atan(Xc/R), which is what prompted checking
     * RENPHO's own spec instead of continuing to assume reactance).
     *
     * This corrects an earlier cross-session-only guess that had
     * RIGHT_ARM_R and RIGHT_LEG_R swapped (indices 0 and 2) - a
     * different session's CSV row happened to have similar arm/leg R
     * values, which same-session verification exposed. The 3-field
     * wholeBodyZ sum in publishResult was unaffected by that swap (same
     * three raw fields either way), but per-segment labeling was wrong
     * and is now fixed.
     *
     * Confidence caveat: still only one device/person across one
     * capture file - a third sample (different unit or body type) would
     * further rule out coincidence, especially for the two "close but
     * not exact" fields above.
     */
    private fun parseSegmentalImpedance(full: ByteArray): IntArray {
        val block = full.copyOfRange(16, 32)
        return IntArray(8) { i ->
            ((block[i * 2].toInt() and 0xFF) shl 8) or (block[i * 2 + 1].toInt() and 0xFF)
        }
    }

    /**
     * Left Arm's 20kHz resistance is the one segment value the scale never
     * sends (see parseSegmentalImpedance doc) - but its 100kHz counterpart
     * (LEFT_ARM_R_HF) is real, per-person data, and the R-MSC01's DF-BIA
     * measurement (20kHz + 100kHz, confirmed via RENPHO's own product spec
     * - see class doc CONFIRMED) means every segment's 100kHz/20kHz ratio
     * reflects the same underlying R0/R-infinity relationship. So Left
     * Arm's missing 20kHz value can be approximated from its 100kHz value
     * using the average ratio of the 3 limbs where both are known:
     *
     *   estimated Left Arm 20kHz R =
     *     LEFT_ARM_R_HF / avg(RIGHT_ARM_R_HF/RIGHT_ARM_R,
     *                          LEFT_LEG_R_HF/LEFT_LEG_R,
     *                          RIGHT_LEG_R_HF/RIGHT_LEG_R)
     *
     * Checked against both known same-session CSV samples: 1.5 ohm error
     * at 95.00 kg, 0.4 ohm error at 102.5 kg - see class doc CONFIRMED.
     * Same single-person/device caveat as the rest of this file: the
     * ~0.87 ratio itself is unverified across different body types.
     *
     * Returns null (caller falls back to Right Arm alone) if the ratio
     * can't be computed sanely, or the estimate lands outside a loose
     * plausible range for a limb's resistance (50-500 ohm) - guards
     * against a corrupt/zero reading rather than storing garbage.
     */
    private fun estimateLeftArmR(impedance: IntArray): Double? {
        val avgRatio = (
            impedance[RIGHT_ARM_R_HF].toDouble() / impedance[RIGHT_ARM_R] +
                impedance[LEFT_LEG_R_HF].toDouble() / impedance[LEFT_LEG_R] +
                impedance[RIGHT_LEG_R_HF].toDouble() / impedance[RIGHT_LEG_R]
            ) / 3.0
        if (!avgRatio.isFinite() || avgRatio <= 0.0) return null

        val estimate = impedance[LEFT_ARM_R_HF] / avgRatio
        return estimate.takeIf { it.isFinite() && it in 500.0..5000.0 }
    }
}