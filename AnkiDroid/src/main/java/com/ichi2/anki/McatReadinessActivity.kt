/*
 *  Copyright (c) 2026 MCAT Readygauge (fork addition)
 *
 *  This program is free software; you can redistribute it and/or modify it under
 *  the terms of the GNU General Public License as published by the Free Software
 *  Foundation; either version 3 of the License, or (at your option) any later
 *  version.
 *
 *  This program is distributed in the hope that it will be useful, but WITHOUT ANY
 *  WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 *  PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License along with
 *  this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.ichi2.anki

import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import anki.stats.ReadinessParams
import anki.stats.ReadinessRequest
import anki.stats.ReadinessResponse
import anki.stats.ReadinessSectionInput
import org.json.JSONObject

/**
 * In-app MCAT readiness screen for the phone. Calls the shared Rust engine's
 * `ComputeReadiness` RPC (the same one the desktop uses) and shows the three
 * separate scores per section with their evidence + the give-up rule. Memory is
 * measured live from the user's reviews on this device; Performance reflects the
 * in-app question checks taken on desktop and synced via the shared collection.
 */
class McatReadinessActivity : AnkiActivity() {
    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        if (showedActivityFailedScreen(savedInstanceState)) return
        super.onCreate(savedInstanceState)
        title = "MCAT Readiness"

        output =
            TextView(this).apply {
                setPadding(48, 48, 48, 48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                text = "Computing readiness from the shared engine…"
            }
        setContentView(ScrollView(this).apply { addView(output) })

        launchCatchingTask {
            withProgress {
                val response =
                    CollectionManager.withCol {
                        val perf = readPerf(this)
                        val bytes = backend.computeReadinessRaw(buildRequest(perf).toByteArray())
                        ReadinessResponse.parseFrom(bytes)
                    }
                output.text = render(response)
            }
        }
    }

    private fun buildRequest(perf: Map<String, Pair<Int, Int>>): ReadinessRequest {
        val req =
            ReadinessRequest
                .newBuilder()
                .setSearch("")
                .setMasteredThreshold(0.7f)
        for ((section, weights) in OUTLINE) {
            val (correct, total) = perf[section] ?: (0 to 0)
            val pS = if (total > 0) correct.toFloat() / total else 0f
            val thetaSe = if (total > 0) (1.5f / Math.sqrt((total + 1).toDouble()).toFloat()) else 9.9f
            req.addSections(
                ReadinessSectionInput
                    .newBuilder()
                    .setSection(section)
                    .setTopicPrefix("mcat::" + section.lowercase())
                    .putAllTopicWeights(weights)
                    .setPerformance(pS)
                    .setThetaSe(thetaSe)
                    .setAlphaSpace(1.0f)
                    .setAlphaInter(1.0f)
                    .setAlphaTest(1.0f)
                    .build(),
            )
        }
        req.params =
            ReadinessParams
                .newBuilder()
                .setB0(-1.0f)
                .setBM(1.3f)
                .setBP(2.2f)
                .setBC(0.5f)
                .setMinGradedReviews(200)
                .setMinCoverage(0.5f)
                .setMaxIrtSe(0.5f)
                .build()
        return req.build()
    }

    private fun readPerf(col: com.ichi2.anki.libanki.Collection): Map<String, Pair<Int, Int>> =
        try {
            val raw = col.backend.getConfigJson("mcat_perf").toStringUtf8()
            val obj = JSONObject(raw)
            buildMap {
                for (sec in OUTLINE.keys) {
                    obj.optJSONObject(sec)?.let { put(sec, it.optInt("correct") to it.optInt("total")) }
                }
            }
        } catch (e: Exception) {
            emptyMap()
        }

    private fun render(resp: ReadinessResponse): String =
        buildString {
            val total = resp.total
            appendLine("MCAT READINESS")
            appendLine("==============================")
            if (total.abstained) {
                appendLine("Projected MCAT: — withheld —")
                appendLine("Not enough evidence in: " + total.missingList.joinToString(", "))
                appendLine(
                    "\nThis is intentional: the app refuses to guess until each section has " +
                        "200+ graded reviews and 50%+ coverage. Keep reviewing — sections unlock " +
                        "as evidence accumulates.",
                )
            } else {
                appendLine("Projected MCAT: ${total.value.toInt()}  (range ${total.rangeLo.toInt()}–${total.rangeHi.toInt()})")
            }
            appendLine()
            if (resp.nextActionsList.isNotEmpty()) {
                appendLine("DO THIS NEXT (highest points at stake)")
                appendLine("------------------------------")
                resp.nextActionsList.forEachIndexed { i, a ->
                    val label = if (a.topicId.isEmpty()) "${a.section} question check" else shortTopic(a.topicId)
                    appendLine("${i + 1}. [${a.actionType}] ${a.section} · $label")
                    appendLine("   ${a.reason}")
                }
                appendLine()
            }
            for (s in resp.sectionsList) {
                appendLine("[${s.section}] ${SECTION_NAMES[s.section]}")
                appendLine("  coverage ${s.memory.coveragePct.toInt()}% · ${s.memory.gradedReviews} reviews")
                appendLine(
                    "  Memory      ${"%.2f".format(
                        s.memory.value,
                    )}  [${"%.2f".format(s.memory.rangeLo)}–${"%.2f".format(s.memory.rangeHi)}]",
                )
                appendLine("  Performance ${"%.2f".format(s.performance.value)}")
                if (s.readiness.abstained) {
                    appendLine("  Readiness   withheld → need ${s.readiness.missingList.joinToString(", ")}")
                } else {
                    appendLine(
                        "  Readiness   ${s.readiness.value.toInt()}  [${s.readiness.rangeLo.toInt()}–${s.readiness.rangeHi.toInt()}]  (${s.readiness.confidence})",
                    )
                }
                appendLine("  Next best   ${shortTopic(s.nextBestTopic)}")
                appendLine()
            }
            appendLine("Memory is live FSRS from your reviews. Performance comes from in-app")
            appendLine("question checks (taken on desktop, synced here). The section→score map")
            appendLine("is evidence-based but not yet field-calibrated.")
        }

    private fun shortTopic(id: String): String = if (id.isEmpty()) "—" else id.substringAfterLast("::").replace('_', ' ')

    companion object {
        // <OUTLINE-GEN> generated from data/aamc_outline.json by analysis/gen_outline_maps.py -- do not edit by hand
        val SECTION_NAMES =
            mapOf(
                "BB" to "Biological & Biochemical",
                "CP" to "Chemical & Physical",
                "PS" to "Psych / Social",
                "CARS" to "Critical Analysis & Reasoning",
            )

        // AAMC outline weights (section -> {topic_id: within-section weight}).
        val OUTLINE: Map<String, Map<String, Float>> =
            mapOf(
                "BB" to
                    mapOf(
                        "mcat::bb::amino_acids_proteins" to 0.16f,
                        "mcat::bb::enzymes" to 0.14f,
                        "mcat::bb::nucleic_acids" to 0.12f,
                        "mcat::bb::metabolism" to 0.14f,
                        "mcat::bb::cell_biology" to 0.12f,
                        "mcat::bb::microbiology" to 0.06f,
                        "mcat::bb::genetics" to 0.1f,
                        "mcat::bb::organ_systems" to 0.16f,
                    ),
                "CP" to
                    mapOf(
                        "mcat::cp::atomic_structure" to 0.08f,
                        "mcat::cp::bonding" to 0.08f,
                        "mcat::cp::thermodynamics" to 0.12f,
                        "mcat::cp::kinetics" to 0.12f,
                        "mcat::cp::acids_bases" to 0.12f,
                        "mcat::cp::electrochemistry" to 0.08f,
                        "mcat::cp::mechanics" to 0.12f,
                        "mcat::cp::electrostatics_circuits" to 0.1f,
                        "mcat::cp::optics_sound" to 0.08f,
                        "mcat::cp::organic_chemistry" to 0.1f,
                    ),
                "PS" to
                    mapOf(
                        "mcat::ps::sensation_perception" to 0.12f,
                        "mcat::ps::learning_memory" to 0.14f,
                        "mcat::ps::cognition_language" to 0.12f,
                        "mcat::ps::motivation_emotion" to 0.12f,
                        "mcat::ps::identity_personality" to 0.12f,
                        "mcat::ps::social_processes" to 0.14f,
                        "mcat::ps::social_structure" to 0.12f,
                        "mcat::ps::demographics_inequality" to 0.12f,
                    ),
                "CARS" to
                    mapOf(
                        "mcat::cars::foundations_comprehension" to 0.3f,
                        "mcat::cars::reasoning_within_text" to 0.3f,
                        "mcat::cars::reasoning_beyond_text" to 0.4f,
                    ),
            )
        // </OUTLINE-GEN>
    }
}
