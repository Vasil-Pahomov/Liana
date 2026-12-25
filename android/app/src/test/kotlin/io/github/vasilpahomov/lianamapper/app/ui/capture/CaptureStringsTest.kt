package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.pose
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.preview
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.ready
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.reconstruction
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.record
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.summary
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import io.github.vasilpahomov.lianamapper.capture.CaptureNotice
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.InterruptReason
import io.github.vasilpahomov.lianamapper.capture.LinkHealth
import io.github.vasilpahomov.lianamapper.capture.ShownPattern
import io.github.vasilpahomov.lianamapper.capture.StationProgress
import io.github.vasilpahomov.lianamapper.capture.StationRejection
import io.github.vasilpahomov.lianamapper.capture.StationResult
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.w3c.dom.Element

/**
 * The capture strings exist in both languages, agree in their arguments, and every text the code builds - from
 * every enum value and the representative states - names a string that exists with the arguments it is given.
 * A wrong argument type would only show on a phone, as a crash in String.format.
 */
class CaptureStringsTest {
    private class Strings(val strings: Map<String, String>, val plurals: Map<String, Map<String, String>>) {
        val names: Set<String> get() = strings.keys + plurals.keys

        /** the texts of a name: one for a string, one per quantity for plurals */
        fun texts(name: String): List<String> = strings[name]?.let { listOf(it) } ?: plurals[name]?.values?.toList().orEmpty()
    }

    private data class Placeholder(val index: Int, val conversion: Char)

    private val english = parse(File("src/main/res/values/strings_capture.xml"))
    private val russian = parse(File("src/main/res/values-ru/strings_capture.xml"))
    private val languages = listOf("en" to english, "ru" to russian)

    private val stringNames: Map<Int, String> = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    private val pluralNames: Map<Int, String> = R.plurals::class.java.fields.associate { it.getInt(null) to it.name }

    // ---- the two files ----

    @Test
    fun `both languages have the same names, all prefixed`() {
        assertTrue(english.names.isNotEmpty())
        assertEquals(english.names.sorted(), russian.names.sorted())
        for (name in english.names) assertTrue(name.startsWith("capture_"), "$name is not prefixed capture_")
        assertEquals(english.plurals.keys, russian.plurals.keys)
    }

    @Test
    fun `plurals have the quantities each language needs`() {
        for ((name, items) in english.plurals) assertEquals(setOf("one", "other"), items.keys, name)
        for ((name, items) in russian.plurals) assertEquals(setOf("one", "few", "many", "other"), items.keys, name)
    }

    @Test
    fun `placeholders are positional and agree between the languages`() {
        for (name in english.names) {
            val expected = placeholders(english.texts(name).last())
            for ((language, strings) in languages) {
                for (text in strings.texts(name)) assertEquals(expected, placeholders(text), "$language $name: $text")
            }
        }
    }

    @Test
    fun `texts are safe for aapt and for the formatter`() {
        for ((language, strings) in languages) {
            for (name in strings.names) {
                for (text in strings.texts(name)) {
                    assertTrue(Regex("""(?<!\\)['"]""").find(text) == null, "$language $name: unescaped quote in $text")
                    assertTrue(text.isNotBlank(), "$language $name is blank")
                    // getString(id) without arguments does not format: a "%%" would show as is
                    if (placeholders(text).isEmpty()) assertTrue("%" !in text, "$language $name: % without arguments")
                }
            }
        }
    }

    @Test
    fun `a verdict names its noun, so that the adjective agrees with it`() {
        // "отличная" alone agrees with "карта" or "точность" only by luck: the phrase carries its noun
        for (verdict in MapVerdict.entries) {
            val name = stringNames.getValue(idOf(CaptureTexts.verdict(verdict)))
            val en = english.strings.getValue(name)
            val ru = russian.strings.getValue(name)
            assertTrue(en.endsWith(" accuracy") || en.endsWith(" map"), "en $name: $en")
            val (noun, adjective) = ru.split(' ').also { assertEquals(2, it.size, "ru $name: $ru") }
            assertTrue(noun == "точность" || noun == "карта", "ru $name: $ru")
            // both nouns are feminine: the full adjective ends in -ая ("отличная") or -яя ("средняя")
            assertTrue(adjective.endsWith("ая") || adjective.endsWith("яя"), "ru $name: $ru")
        }
    }

    @Test
    fun `a camera going right is the object turned clockwise, its near side to the left`() {
        // Advice.degrees > 0 sends the camera to the right around the object: counter-clockwise seen from above
        for (advice in listOf("second", "move", "improve")) {
            val cw = "capture_advice_turn_${advice}_cw"
            val enCw = english.strings.getValue(cw)
            assertTrue(" clockwise" in enCw && "anticlockwise" !in enCw && "to the left" in enCw, "en $cw: $enCw")
            val ruCw = russian.strings.getValue(cw)
            assertTrue("по часовой" in ruCw && "против" !in ruCw && "влево" in ruCw, "ru $cw: $ruCw")
            val ccw = "capture_advice_turn_${advice}_ccw"
            val enCcw = english.strings.getValue(ccw)
            assertTrue("anticlockwise" in enCcw && "to the right" in enCcw, "en $ccw: $enCcw")
            val ruCcw = russian.strings.getValue(ccw)
            assertTrue("против часовой" in ruCcw && "вправо" in ruCcw, "ru $ccw: $ruCcw")
        }
    }

    @Test
    fun `the demo turns the garland clockwise with the steps that walk the camera to the right`() {
        val screenEnglish = parse(File("src/main/res/values/strings.xml"))
        val screenRussian = parse(File("src/main/res/values-ru/strings.xml"))
        // the labels are the same in every language (translatable="false"): the arrows tell the sense
        assertTrue("↻" in screenEnglish.strings.getValue("screen_capture_turn_cw"))
        assertTrue("↺" in screenEnglish.strings.getValue("screen_capture_turn_ccw"))
        // the buttons say it to a screen reader, and the line under them how far the garland is turned
        val clockwise = listOf(
            "en" to screenEnglish.strings.getValue("screen_capture_turn_cw_description"),
            "en" to english.strings.getValue("capture_demo_turned_cw"),
            "ru" to screenRussian.strings.getValue("screen_capture_turn_cw_description"),
            "ru" to russian.strings.getValue("capture_demo_turned_cw"),
        )
        for ((language, text) in clockwise) {
            val fits = when (language) {
                "en" -> " clockwise" in text && "anticlockwise" !in text
                else -> "по часовой" in text && "против" !in text
            }
            assertTrue(fits, "$language: $text")
            assertEquals(setOf(Placeholder(1, 'd')), placeholders(text), "$language: $text")
        }
        val anticlockwise = listOf(
            "en" to screenEnglish.strings.getValue("screen_capture_turn_ccw_description"),
            "en" to english.strings.getValue("capture_demo_turned_ccw"),
            "ru" to screenRussian.strings.getValue("screen_capture_turn_ccw_description"),
            "ru" to russian.strings.getValue("capture_demo_turned_ccw"),
        )
        for ((language, text) in anticlockwise) {
            val fits = if (language == "en") "anticlockwise" in text else "против часовой" in text
            assertTrue(fits, "$language: $text")
            assertEquals(setOf(Placeholder(1, 'd')), placeholders(text), "$language: $text")
        }
    }

    @Test
    fun `the LED statuses are named only here, the same for one LED and for many`() {
        for (file in listOf("values/strings_viewer.xml", "values-ru/strings_viewer.xml", "values/strings.xml", "values-ru/strings.xml")) {
            val own = parse(File("src/main/res/$file")).names.filter { STATUS_NAME.containsMatchIn(it) }
            assertTrue(own.isEmpty(), "$file names a status of its own: $own")
        }
        for ((language, strings) in languages) {
            val names = LedStatus.entries.map { strings.strings.getValue(stringNames.getValue(CaptureTexts.ledStatusRes(it))) }
            assertEquals(names.size, names.toSet().size, "$language: $names")
            // "Verified (3+ views)" read as a plural verb beside a single LED in the viewer
            for (name in names) assertTrue(name.none { it == '(' }, "$language: $name")
        }
    }

    private fun idOf(text: UiText): Int = when (text) {
        is UiText.Res -> text.id
        is UiText.Plural -> text.id
    }

    // ---- what the code uses ----

    @Test
    fun `every text the code builds exists in both languages with fitting arguments`() {
        val texts = allTexts()
        assertTrue(texts.size > 150, "only ${texts.size} texts")
        for (text in texts) check(text)
    }

    @Test
    fun `every string the components name exists in both languages`() {
        val sources = File("src/main/kotlin/io/github/vasilpahomov/lianamapper/app/ui/capture")
        assertTrue(sources.isDirectory, "run from the module directory: ${File(".").absolutePath}")
        val used = HashSet<String>()
        sources.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            Regex("""R\.(string|plurals)\.(capture_\w+)""").findAll(file.readText()).forEach { used += it.groupValues[2] }
        }
        assertTrue(used.size > 100, "only ${used.size} names found")
        val built = allTexts().flatMap { nestedNames(it) }.toSet()
        for (name in used) {
            for ((language, strings) in languages) assertTrue(name in strings.names, "$name is missing in $language")
            // a string the composables format themselves must be listed with its argument types below
            if (placeholders(english.texts(name).first()).isNotEmpty()) {
                assertTrue(name in built || name in DIRECT_USES, "$name takes arguments: list it in DIRECT_USES")
            }
        }
        for ((name, types) in DIRECT_USES) {
            assertTrue(name in used, "$name is listed but not used")
            checkArguments(name, types.map(::sample))
        }
    }

    // ---- helpers ----

    private fun nestedNames(text: UiText): List<String> = when (text) {
        is UiText.Res -> listOfNotNull(stringNames[text.id]) + text.args.filterIsInstance<UiText>().flatMap(::nestedNames)
        is UiText.Plural -> listOfNotNull(pluralNames[text.id]) + text.args.filterIsInstance<UiText>().flatMap(::nestedNames)
    }

    private fun check(text: UiText) {
        val (name, args) = when (text) {
            is UiText.Res -> (stringNames[text.id] ?: fail("no string with id ${text.id}")) to text.args
            is UiText.Plural -> (pluralNames[text.id] ?: fail("no plurals with id ${text.id}")) to
                text.args.ifEmpty { listOf(text.count) }
        }
        if (text is UiText.Res) assertTrue(name in english.strings, "$name is not a string of strings_capture.xml")
        if (text is UiText.Plural) assertTrue(name in english.plurals, "$name is not plurals of strings_capture.xml")
        checkArguments(name, args)
        args.filterIsInstance<UiText>().forEach(::check)
    }

    private fun checkArguments(name: String, args: List<Any>) {
        for ((language, strings) in languages) {
            val texts = strings.texts(name)
            assertTrue(texts.isNotEmpty(), "$name is missing in $language")
            for (text in texts) {
                val found = placeholders(text)
                assertEquals(args.size, found.maxOfOrNull { it.index } ?: 0, "$language $name: ${args.size} arguments for $text")
                for (p in found) {
                    val arg = args[p.index - 1]
                    val fits = when (p.conversion) {
                        'd' -> arg is Int || arg is Long
                        'f' -> arg is Double || arg is Float
                        's' -> true
                        else -> false
                    }
                    assertTrue(fits, "$language $name: %${p.index}\$${p.conversion} gets ${arg::class.simpleName}")
                }
                // and the formatter itself agrees, in the locale of the language
                val formatted = args.map { if (it is UiText) "text" else it }.toTypedArray()
                if (args.isNotEmpty()) String.format(Locale.forLanguageTag(language), unescape(text), *formatted)
            }
        }
    }

    private fun placeholders(text: String): Set<Placeholder> {
        val result = HashSet<Placeholder>()
        for (m in PLACEHOLDER.findAll(text)) {
            val conversion = m.groupValues[3].single()
            if (conversion == '%') continue
            val index = m.groupValues[1].toIntOrNull() ?: fail("not positional: ${m.value} in $text")
            result += Placeholder(index, conversion)
        }
        return result
    }

    private fun unescape(text: String): String =
        text.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n").replace("\\@", "@").replace("\\?", "?")

    private fun parse(file: File): Strings {
        assertTrue(file.isFile, "no ${file.absolutePath}")
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val strings = LinkedHashMap<String, String>()
        val plurals = LinkedHashMap<String, Map<String, String>>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            val name = node.getAttribute("name")
            when (node.tagName) {
                "string" -> assertTrue(strings.put(name, node.textContent) == null, "$name twice in $file")
                "plurals" -> {
                    val items = LinkedHashMap<String, String>()
                    val list = node.getElementsByTagName("item")
                    for (k in 0 until list.length) {
                        val item = list.item(k) as Element
                        items[item.getAttribute("quantity")] = item.textContent
                    }
                    assertTrue(plurals.put(name, items) == null, "$name twice in $file")
                }
                else -> fail("unexpected <${node.tagName}> in $file")
            }
        }
        return Strings(strings, plurals)
    }

    /** Every text the capture components build: each enum value and the representative states. */
    private fun allTexts(): List<UiText> = buildList {
        val phases = listOf(
            CapturePhase.Idle, CapturePhase.Connecting, CapturePhase.Standby, CapturePhase.Aiming, CapturePhase.Capturing,
        ) + InterruptReason.entries.flatMap { reason ->
            listOf(true, false).map { CapturePhase.Interrupted(reason, stationDropped = it, possibleBrownOut = it) }
        } + LinkFailure.entries.map { CapturePhase.Failed(it) }
        for (phase in phases) add(CaptureTexts.phase(phase))

        for (hint in AimHint.entries) add(CaptureTexts.aimHint(hint))
        for (problem in StationProblem.entries) {
            for (motion in MotionTolerance.entries) {
                for (method in CaptureMethod.entries) add(CaptureTexts.problem(problem, motion, method))
            }
            for (method in CaptureMethod.entries) add(CaptureTexts.problemShort(problem, method))
        }
        // too few LEDs with the counts of the decoder, one and many of them
        for (decoded in listOf(1, 3, 12, 21)) {
            val counts = StationDiagnostics(peaksInReference = 340, ledsDecoded = decoded, ledsNeeded = 20)
            add(CaptureTexts.problem(StationProblem.TOO_FEW_LEDS, diagnostics = counts))
        }
        for (rejection in StationRejection.entries) add(CaptureTexts.rejection(rejection))
        for (warning in ReconWarning.entries) {
            for (objectTurned in listOf(false, true)) add(CaptureTexts.warning(warning, objectTurned))
        }
        for (method in CaptureMethod.entries) add(CaptureTexts.duplicate(4, method))
        for (status in LedStatus.entries) add(CaptureTexts.ledStatus(status))
        for (failure in LinkFailure.entries) for (detail in listOf("", "ota", "nostrip", "dark", "other")) {
            add(CaptureTexts.linkFailure(failure, detail))
        }
        // beyond 180 in magnitude: the net turn of a turned object
        val turns = listOf(Double.NaN, 0.0, 1.0, 33.0, -33.0, 180.0, -210.0, 205.0)
        for (kind in AdviceKind.entries) for (degrees in turns) {
            for (station in listOf(-1, 0, 4)) {
                for (method in CaptureMethod.entries) add(CaptureTexts.advice(Advice(kind, degrees, station), method))
            }
        }
        for ((walked, target) in listOf(10.0 to 35.0, 33.0 to 35.0, 60.0 to 35.0, -20.0 to 35.0, 20.0 to -35.0)) {
            add(CaptureTexts.walk(WalkProgress(walked, target)))
        }
        for (azimuth in listOf(Double.NaN, -90.0, -60.0, -120.0, 90.0)) add(CaptureTexts.azimuth(azimuth))
        for (azimuth in listOf(Double.NaN, -90.0, -60.0, -120.0, 90.0, 300.0)) add(CaptureTexts.demoTurned(azimuth))
        for (verdict in MapVerdict.entries) add(CaptureTexts.verdict(verdict))

        val methods = listOf<CaptureMethod?>(null) + CaptureMethod.entries
        val complaints = listOf(
            emptyList<StationProblem>(), listOf(StationProblem.OUT_OF_FRAME), listOf(StationProblem.CAMERA_MOVED),
        )
        val reflections = listOf(StationProblem.REFLECTIONS)
        val results = (listOf<MotionTolerance?>(null) + MotionTolerance.entries).flatMap { motion ->
            methods.flatMap { method ->
                listOf<StationResult>(
                    StationResult.Added(summary(0, new = 1), motion, method),
                    StationResult.Added(summary(3, new = 12, problems = reflections), motion, method),
                    StationResult.Added(summary(4, new = 0, moved = true), motion, method),
                    StationResult.Added(summary(5, new = 0, duplicateOf = 4), motion, method),
                ) + StationRejection.entries.flatMap { reason ->
                    complaints.map { StationResult.Rejected(reason, it, motion = motion, method = method) }
                }
            }
        }
        val notices = results.map { CaptureNotice.StationFinished(it) } + listOf(
            CaptureNotice.PossibleBrownOut(40, 9.6, 20),
            CaptureNotice.LinkTimeout,
            CaptureNotice.CameraStalled,
            CaptureNotice.CameraError("x"),
            CaptureNotice.ExposureStepped(1),
            CaptureNotice.ExposureStepped(-1),
            CaptureNotice.ReconstructionFailed("x"),
            CaptureNotice.LedCountChanged(200, 150),
            CaptureNotice.InternalError("x"),
        )
        for (notice in notices) CaptureTexts.notice(notice)?.let(::add)

        for (state in states()) {
            val guidance = CaptureTexts.guidance(state)
            add(guidance.headline)
            addAll(guidance.details)
        }
    }

    private fun states(): List<CaptureState> {
        val model = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0), pose(2, null)),
            listOf(Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = 2), Advice(AdviceKind.MOVE_AROUND, 35.0, 1)),
        )
        val moving = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1)))
        val complete = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0)),
            listOf(Advice(AdviceKind.COMPLETE), Advice(AdviceKind.IMPROVE_ACCURACY, -40.0, 1)),
            complete = true,
        )
        val two = listOf(record(0), record(1, 30.0))
        val turned = listOf(
            record(0, method = CaptureMethod.TURN_OBJECT),
            record(1, method = CaptureMethod.TURN_OBJECT, duplicateOf = 0),
        )
        val repeated = StationResult.Added(summary(1, duplicateOf = 0), method = CaptureMethod.TURN_OBJECT)
        fun CaptureState.turning(settled: Boolean = true, moved: Boolean = false) =
            copy(method = CaptureMethod.TURN_OBJECT, objectSettled = settled, objectMoved = moved)
        val turning = listOf(
            ready().turning(settled = false),
            ready().turning(),
            ready(listOf(record(0, method = CaptureMethod.TURN_OBJECT))).turning(),
            ready(listOf(record(0, method = CaptureMethod.TURN_OBJECT))).turning(moved = true),
            ready(turned, model).turning().copy(lastStation = repeated),
            ready(turned, model).turning(moved = true),
            ready(turned, moving).turning(settled = false).copy(lastStation = repeated),
            ready(turned, moving).turning(settled = false, moved = true),
            ready(turned, moving).turning(moved = true),
            // a complete map with turned stations, turning or walking now: the way back to the front
            ready(turned, complete).turning(),
            ready(turned, complete),
            ready(turned, null).turning(),
        )
        return turning + listOf(
            CaptureState(),
            CaptureState(phase = CapturePhase.Connecting),
            ready().copy(phase = CapturePhase.Capturing, progress = StationProgress(3, 25), preview = null),
            ready().copy(phase = CapturePhase.Capturing, progress = null, preview = null),
            ready().copy(phase = CapturePhase.Standby, cameraAttached = false, preview = null),
            ready().copy(phase = CapturePhase.Standby, shownPattern = ShownPattern(1, 50), preview = null),
            ready().copy(preview = null),
            ready().copy(preview = preview(*AimHint.entries.toTypedArray())),
            ready().copy(preview = preview(*AimHint.entries.toTypedArray()), levelSettled = false),
            ready().copy(levelSettled = false),
            ready().copy(link = LinkHealth(timingCalibrated = false)),
            ready(),
            ready(listOf(record(0)), headingChangeDeg = 14.0),
            ready(two, model),
            ready(two, moving, headingChangeDeg = 20.0),
            ready(two, moving, headingChangeDeg = 50.0),
            ready(two, moving, headingChangeDeg = -20.0),
            ready(two, moving).copy(reconstructing = true),
            ready(two, complete),
            ready(two, null),
            ready(two, moving).copy(lastStation = StationResult.Rejected(StationRejection.UNUSABLE, listOf(StationProblem.CAMERA_MOVED))),
            ready(two, moving).copy(params = MappingParams(150, 100, 1, 15_000)),
        )
    }

    private fun sample(type: KClass<*>): Any = when (type) {
        Int::class -> 7
        Double::class -> 1.5
        String::class -> "x"
        else -> fail("no sample for $type")
    }

    private companion object {
        val PLACEHOLDER = Regex("""%(?:(\d+)\$)?([-#+ 0,(]*\d*(?:\.\d+)?)([a-zA-Z%])""")

        /** a string that names a LED status, as viewer_status_multi did */
        val STATUS_NAME = Regex("""(^|_)status_""")

        /** strings the composables format themselves, with the types of the arguments they pass */
        val DIRECT_USES: Map<String, List<KClass<*>>> = mapOf(
            "capture_stats_stations_value" to listOf(Int::class, Int::class),
            "capture_stats_of_total" to listOf(Int::class, Int::class),
            "capture_stats_level_auto" to listOf(Int::class, Int::class),
            "capture_stats_level_manual" to listOf(Int::class, Int::class),
            "capture_stats_current_value" to listOf(Double::class, Double::class),
            "capture_stats_ms" to listOf(Double::class),
            "capture_stats_px" to listOf(Double::class),
            "capture_stats_accuracy_value" to listOf(Double::class),
            "capture_stats_percent" to listOf(Double::class),
            "capture_station_title" to listOf(Int::class),
            "capture_station_heading" to listOf(Int::class, String::class),
            "capture_station_counts" to listOf(Int::class, Int::class, Int::class),
            "capture_station_problems" to listOf(String::class),
            "capture_station_remove" to listOf(Int::class),
            "capture_station_remove_title" to listOf(Int::class),
            "capture_button_progress" to listOf(Int::class, Int::class),
            "capture_coverage_not_placed" to listOf(String::class),
        )
    }
}
