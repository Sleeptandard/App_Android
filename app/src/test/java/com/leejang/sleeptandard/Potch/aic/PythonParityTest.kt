package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.Potch.V640DpFrame
import java.io.File
import java.io.PrintWriter
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** No weights or user records in this repo. See DEV-002 for local fixture generation. */
class PythonParityTest {
    @Test fun missingOrCorruptModelIsDeadlineOnly() {
        assertNull(AicModel.load(null))
        assertNull(AicModel.load("{}".toByteArray()))
        val aic = AndroidAic(AicModel.load(ByteArray(8873)))
        aic.alarm.arm(5000, 0)
        assertNull(aic.step(null, 1000, false).request)
        assertEquals("deadline", aic.poll(5000)?.kind)
    }

    @Test fun compareToPython() {
        val path = System.getenv("ANDROID_AIC_REFERENCE_DIR")
        assumeTrue("Generate local DEV-002 inputs first", !path.isNullOrBlank())
        val dir = File(checkNotNull(path))
        val runId = dir.resolve("run.txt").readText()
        val bytes = checkNotNull(dir.parentFile).resolve("androidAIC_v1.0.json").readBytes()
        val model = checkNotNull(AicModel.load(bytes))
        assertEquals(0.14444355186802432, model.threshold, 0.0)
        bytes[bytes.lastIndex] = 0
        assertNull(AicModel.load(bytes))
        val gates = dir.resolve("gates.tsv").readLines()
        assertEquals(3, gates.size)
        val values = listOf(Math.nextDown(model.threshold), model.threshold, Math.nextUp(model.threshold))
        gates.forEachIndexed { i, row ->
            val (q, kind, time) = row.split('\t')
            assertEquals(values[i], q.toDouble(), 0.0)
            val alarm = AlarmPolicy(model.threshold)
            alarm.arm(1920000, 0)
            val obs = Observation(720,720.0,720000,"G",DoubleArray(5) { .2 },10,q.toDouble(),"ok")
            val req = checkNotNull(alarm.poll(720000,obs) ?: alarm.poll(1920000))
            assertEquals(kind,req.kind)
            assertEquals(time.toLong(),req.requestedMs)
        }

        val prototypes = mutableMapOf<String, V640DpFrame>()
        val output = dir.resolve("kotlin.tsv")
        output.printWriter(Charsets.UTF_8).use { writer ->
            dir.resolve("frames.tsv").bufferedReader().use { reader ->
                val header = reader.readLine().split('\t')
                reader.forEachLine { line ->
                    val parts = line.split('\t')
                    val name = parts.first()
                    val dp = buildFrame(header.drop(1).zip(parts.drop(1).map(String::toDouble)).toMap())
                    if (name.startsWith("case")) {
                        prototypes[name] = dp
                    } else {
                        val stage = model.estimate(AicFrame.fromDp(dp))
                        val obs = Observation(
                            690, 690.0, 690000, stage?.route ?: "-", stage?.scores,
                            if (stage == null) 0 else 10, stage?.let { model.alarmScore(it.scores) },
                            if (stage == null) "unavailable" else "ok"
                        )
                        write(writer, name, 0, obs, null, model.threshold)
                    }
                }
            }
            assertEquals(14, prototypes.size)
            var previous = ""
            var aic = AndroidAic(model)
            var starts = 0
            dir.resolve("ticks.tsv").forEachLine { line ->
                val p = line.split('\t')
                val name = p[0]
                val index = p[1].toInt()
                val target = p[2].toLong()
                if (name != previous) {
                    if (previous.isNotEmpty()) assertEquals(previous, 1, starts)
                    previous = name
                    starts = 0
                    aic = AndroidAic(model)
                    aic.alarm.arm(target, 0)
                }
                val frame = if (p[8] == "none") null else {
                    AicFrame.fromDp(prototypes.getValue(p[8]).copy(elapsedS = p[3].toDouble()))
                }
                val now = p[4].toLong()
                val update = aic.step(frame, now, p[7] == "1", p[5].toLong(), p[6].toLong())
                val req = update.request ?: if (now == target) aic.poll(now) else null
                write(writer, name, index, update.observation, req, model.threshold)
                if (req != null) {
                    assertEquals(target, req.targetMs)
                    assertTrue(aic.alarm.dispatch(req,now) { starts++; true })
                }
            }
            assertEquals(1, starts)
        }

        // Compare without rounding or conflating abstention with zero.
        dir.resolve("python.tsv").bufferedReader().use { expected ->
            output.bufferedReader().use { actual ->
                expected.forEachLine { line ->
                    val x = line.split('\t')
                    val y = checkNotNull(actual.readLine()).split('\t')
                    assertEquals(19, x.size)
                    assertEquals(x.size, y.size)
                    for (i in x.indices) {
                        val location = "${x[0]} tick ${x[1]}, column $i"
                        if ((i == 3 || i in 9..14 || i == 18) && x[i] != "-" && y[i] != "-") {
                            val tolerance = when (i) {
                                3 -> 0.0
                                in 9..13 -> 1e-10
                                else -> 1e-12
                            }
                            assertTrue(location, abs(x[i].toDouble() - y[i].toDouble()) <= tolerance)
                        } else {
                            assertEquals(location, x[i], y[i])
                        }
                    }
                }
                assertNull(actual.readLine())
            }
        }
        dir.resolve("jvm_pass.txt").writeText(runId)
    }

    private fun write(
        out: PrintWriter, name: String, index: Int, obs: Observation?, req: Request?, threshold: Double
    ) {
        val stage = obs?.scores?.let { scores -> AicModel.labels[scores.indices.maxBy { scores[it] }] }
        val crossed = obs?.q?.let { if (it >= threshold) 1 else 0 }
        val row = listOf(
            name, index, obs?.boundaryS, obs?.elapsedS, obs?.readyMs, obs?.route, obs?.status,
            obs?.consecutive, stage, *(Array(5) { obs?.scores?.get(it) }),
            obs?.q, crossed, req?.kind, req?.requestedMs, req?.q
        )
        out.println(row.joinToString("\t") { it?.toString() ?: "-" })
    }

}

/** Construct the real DP output type, including unrelated sentinels to catch wrong field reads. */
internal fun buildFrame(x: Map<String, Double>) = V640DpFrame(
    elapsedS = 690.0, validMask = x.getValue("valid_mask"), leadOffFlag = x.getValue("lead_off_flag"),
    sqiEcg = -11.0, sqiPpg = -12.0, sqiResp = x.getValue("sqi_resp"),
    hr10s = x.getValue("hr_10s"), hr30s = x.getValue("hr_30s"), hrBurstPct = x.getValue("hr_burst_pct"),
    hrvRmssd30s = x.getValue("hrv_rmssd_30s"), hrvRmssd180s = x.getValue("hrv_rmssd_180s"),
    hrvSdnn180s = x.getValue("hrv_sdnn_180s"), hrvPnn50_180s = x.getValue("hrv_pnn50_180s"),
    hrvLf180s = x.getValue("hrv_lf_180s"), hrvHf180s = x.getValue("hrv_hf_180s"),
    hrvLfHf180s = x.getValue("hrv_lf_hf_180s"), respRr60s = x.getValue("resp_rr_60s"),
    respRrvRmssd180s = x.getValue("resp_rrv_rmssd_180s"), respRrvSdbb180s = x.getValue("resp_rrv_sdbb_180s"),
    respEntropy60s = x.getValue("resp_entropy_60s"), respAmpBurst = x.getValue("resp_amp_burst"),
    accX = -1.0, accY = -2.0, accZ = -3.0, accAct1sMg = -4.0, accAct10sMg = -5.0,
    accAct30sMg = -6.0, accTiltDeg = -7.0, accSustainedS = -8.0,
    ppgPiPct = -9.0, ppgPwadDropPct = -10.0, pttMs20s = -13.0, pttDropMs = -14.0,
    hrSource = x.getValue("hr_source"), hrvLfHfValid = x.getValue("hrv_lf_hf_valid"),
    hrChange3m = x.getValue("hr_change_3m"), rrChange3m = x.getValue("rr_change_3m"),
    accMicroVar = -15.0, accMicroMaxDeltaG = -16.0, accMicroEvent = -17.0, accStrongMotion = -18.0,
    ppgHrGreen = -19.0, ppgHr3ChGated = -20.0, ppgHrQuality = -21.0
)
