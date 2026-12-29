package com.leejang.sleeptandard.Potch.aic

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class StageEstimate(val route: String, val scores: DoubleArray) {
    val stage: String get() = AicModel.labels[scores.indices.maxBy { scores[it] }]
}

/** DEV-001. The artifact is supplied by the caller, never fetched or refitted here. */
internal class AicModel private constructor(record: JsonObject) {
    private val sse = record.getValue("sse").jsonObject
    private val routes = sse.getValue("routes").jsonObject
    private val g = Route("G", routes.getValue("G").jsonObject, AicFrame.features)
    private val c = Route("C", routes.getValue("C").jsonObject, AicFrame.respiratoryFeatures)
    private val head = record.getValue("head").jsonObject
    private val scale = Scale(head, labels.size)
    private val beta = head.getValue("beta").numbers(labels.size + 1)
    val threshold = record.getValue("threshold").jsonPrimitive.double

    init {
        require(record.text("version") == "androidAIC/1.0" && record.text("alarm") == "E-003/A")
        require(record.strings("inputs") == labels && sse.strings("labels") == labels)
        require(sse.text("version") == "SSE.jund/E-001" && sse.strings("features") == AicFrame.features)
        require(routes.keys == setOf("G", "C") && threshold > 0 && threshold < 1)
        with(record.getValue("policy").jsonObject) {
            require(text("epoch_seconds") == "30" && text("first_sse_seconds") == "420")
            require(text("consecutive") == "10" && text("window_seconds") == "1200")
            require(text("comparison") == ">=" && text("quantile") == "0.95")
        }
    }

    fun estimate(frame: AicFrame): StageEstimate? {
        val x = frame.screened() ?: return null
        return (if (x.size == AicFrame.features.size) g else c).predict(x)
    }

    fun alarmScore(scores: DoubleArray): Double {
        require(scores.size == labels.size && scores.all { it in 0.0..1.0 })
        require(abs(scores.sum() - 1.0) <= 1e-10)
        var logit = beta[0]
        for (i in scores.indices) logit += scale.transform(i, scores[i]) * beta[i + 1]
        return 1.0 / (1.0 + exp(-logit))
    }

    private class Scale(record: JsonObject, size: Int) {
        private val lo = record.getValue("lo").numbers(size)
        private val hi = record.getValue("hi").numbers(size)
        private val mean = record.getValue("mean").numbers(size)
        private val sd = record.getValue("sd").numbers(size)

        init {
            require(lo.indices.all { lo[it] <= hi[it] && sd[it] > 0.0 })
        }

        fun transform(i: Int, value: Double) =
            (value.coerceIn(lo[i], hi[i]) - mean[i]) / sd[i]
    }

    private class Route(val name: String, record: JsonObject, keys: List<String>) {
        private val scale = Scale(record, keys.size)
        private val beta = record.getValue("beta").jsonArray.map { it.numbers(labels.size) }

        init {
            require(record.strings("keys") == keys && beta.size == keys.size + 1)
        }

        fun predict(x: DoubleArray): StageEstimate {
            val logits = DoubleArray(labels.size)
            for (i in x.indices) {
                val z = scale.transform(i, x[i])
                for (j in logits.indices) logits[j] += z * beta[i+1][j]
            }
            for (j in logits.indices) logits[j] += beta[0][j]
            val max = logits.max()
            val mass = DoubleArray(logits.size) { exp(logits[it] - max) }
            val sum = mass.sum()
            for (i in mass.indices) mass[i] /= sum
            return StageEstimate(name, mass)
        }
    }

    companion object {
        const val SHA256 = "ddafa62d83a8ead77fe4e669f78a8134becbf1979745b37719bc6eb7c43a1129"
        val labels = listOf("W", "N1", "N2", "N3", "REM")

        /** On missing, corrupt or mismatched data AndroidAic(null) remains deadline-only. */
        fun load(bytes: ByteArray?): AicModel? {
            if (bytes == null) return null
            val snapshot = bytes.copyOf()
            val digest = MessageDigest.getInstance("SHA-256").digest(snapshot)
            if (digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') } != SHA256) {
                return null
            }
            return try {
                AicModel(Json.parseToJsonElement(snapshot.decodeToString()).jsonObject)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: NoSuchElementException) {
                null
            }
        }
    }
}

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
private fun JsonElement.numbers(size: Int): DoubleArray {
    val a = jsonArray
    require(a.size == size)
    return DoubleArray(size) { a[it].jsonPrimitive.double.also { n -> require(n.isFinite()) } }
}
