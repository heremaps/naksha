@file:Suppress("OPT_IN_USAGE")

package naksha.model

import naksha.base.AnyList
import naksha.base.AnyObject
import naksha.base.Platform
import naksha.base.PlatformUtil
import naksha.base.fn.Fn1
import naksha.geo.LineStringCoord
import naksha.geo.PointCoord
import naksha.geo.PolygonCoord
import naksha.geo.SpLineString
import naksha.geo.SpPoint
import naksha.geo.SpPolygon
import naksha.model.objects.NakshaFeature
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.JsStatic
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * A helper to generate random [NakshaFeature]'s.
 *
 * ## Warning
 * Beware that this class is experimental and subject to change. It's here to generate features as test code.
 * @since 3.0
 */
@JsExport
class RandomFeatures private constructor(private val seed: Int) {
    private val random = Random(seed)
    private var ordinal = 0

    /** Creates a synthetic road segment with a line geometry and nested road attributes. @since 3.0 */
    fun createRoadSegment(): NakshaFeature {
        val longitude = longitude()
        val latitude = latitude()
        val feature = newFeature("RoadSegment")
        feature.geometry = SpLineString(LineStringCoord(
            point(longitude, latitude),
            point(longitude + 10, latitude + delta()),
            point(longitude + 20, latitude + delta()),
        ))
        feature.properties.setRaw("road", AnyObject().apply {
            setRaw("classification", "synthetic neighbourhood collector road")
            setRaw("speedLimit", random.nextInt(20, 91))
            setRaw("access", AnyList().apply { add("motor vehicle access"); add("bicycle access") })
            if (random.nextBoolean()) setRaw("direction", "forward travel only")
        })
        return feature
    }

    /** Creates a synthetic lane group with a closed polygon and nested lane and boundary data. @since 3.0 */
    fun createLaneGroup(): NakshaFeature {
        val longitude = longitude()
        val latitude = latitude()
        val width = delta()
        val height = delta()
        val feature = newFeature("lane.LaneGroup")
        feature.geometry = SpPolygon(PolygonCoord(LineStringCoord(
            point(longitude, latitude), point(longitude + width, latitude),
            point(longitude + width, latitude + height), point(longitude, latitude + height),
            point(longitude, latitude),
        )))
        val laneCount = random.nextInt(1, 5)
        feature.properties.setRaw("lanes", AnyList().apply {
            for (index in 0 until laneCount) add(AnyObject().apply {
                setRaw("index", index)
                setRaw("usage", "general purpose vehicle lane")
                setRaw("widthCm", random.nextInt(260, 401))
            })
        })
        feature.properties.setRaw("boundaries", AnyList().apply {
            for (index in 0..laneCount) add(AnyObject().apply {
                setRaw("index", index)
                setRaw("marking", if (index == 0 || index == laneCount) "solid edge marking" else "broken lane marking")
            })
        })
        feature.properties.setRaw("roadReferences", AnyList().apply {
            add(AnyObject().apply { setRaw("id", "urn:example:RoadSegment:reference-${random.nextInt(32)}") })
        })
        return feature
    }

    /** Creates a synthetic place with a point, names, categories, and nested address data. @since 3.0 */
    fun createPlace(): NakshaFeature {
        val feature = newFeature("Place")
        feature.geometry = SpPoint(point(longitude(), latitude()))
        feature.properties.setRaw("names", AnyList().apply {
            add(AnyObject().apply {
                setRaw("label", "Example place ${random.nextInt(1024)}")
                setRaw("language", "en")
            })
        })
        feature.properties.setRaw("categories", AnyList().apply {
            add("synthetic community services")
            if (random.nextBoolean()) add("synthetic visitor information")
        })
        feature.properties.setRaw("address", AnyObject().apply {
            setRaw("street", "Example Avenue")
            setRaw("locality", "Synthetic Test City")
            if (random.nextBoolean()) setRaw("houseNumber", random.nextInt(1, 1000).toString())
        })
        return feature
    }

    private fun newFeature(kind: String): NakshaFeature = NakshaFeature("urn:example:$kind:$seed:${ordinal++}").apply {
        momType = kind
        properties.setRaw("source", "synthetic global book test feature")
    }

    // Use a decimal grid before conversion to avoid adding floating-point noise to GeoJSON positions.
    private fun longitude(): Int = random.nextInt(-1_200_000, 1_200_001)
    private fun latitude(): Int = random.nextInt(-700_000, 700_001)
    private fun delta(): Int = random.nextInt(1, 16)
    private fun point(longitude: Int, latitude: Int): PointCoord = PointCoord(longitude / 10_000.0, latitude / 10_000.0)

    companion object RandomFeatures_C {
        /** Starts a synthetic sequence. Repeating the same calls with the same seed reproduces the features. @since 3.0 */
        @JsStatic
        @JvmStatic
        fun seeded(seed: Int): RandomFeatures = RandomFeatures(seed)

        /**
         * The key of the first-name property.
         * @since 3.0
         */
        const val FIRST_NAME = "firstName"

        /**
         * The key of the first-name tag.
         * @since 3.0
         */
        const val FIRST_NAME_TAG_PREFIX = "$FIRST_NAME="

        /**
         * The key of the middle-name property.
         * @since 3.0
         */
        const val MIDDLE_NAME = "middleName"

        /**
         * The key of the middle-name tag.
         * @since 3.0
         */
        const val MIDDLE_NAME_TAG_PREFIX = "$MIDDLE_NAME="

        /**
         * The key of the last-name property.
         * @since 3.0
         */
        const val LAST_NAME = "lastName"

        /**
         * The key of the last-name tag.
         * @since 3.0
         */
        const val LAST_NAME_TAG_PREFIX = "$LAST_NAME="

        /**
         * The key of the full-name property.
         * @since 3.0
         */
        const val NAME = "name"

        /**
         * The key of the age property _(a value between `10` and `100`, with much more values close to 10 than to 100)_.
         * @since 3.0
         */
        const val AGE = "age"

        /**
         * The key of the age tag.
         * @since 3.0
         */
        const val AGE_TAG_PREFIX = "$AGE:="

        /**
         * Generates random [NakshaFeature] objects.
         * @param count the amount of random features to generate.
         * @return a list of [NakshaFeature], randomly generated.
         * @since 3.0
         */
        @JsName("randomNakshaFeatures")
        @JsStatic
        @JvmStatic
        fun randomFeatures(count: Int): List<NakshaFeature> = randomFeatures(count) { it }

        /**
         * Generate random features, invoking a mutator method that can modify them, and then shall return cast into some specific desired type.
         * @param count the amount of random features to generate.
         * @param mutator a function called with the random [NakshaFeature], which may mutate the features, and then return it, optionally as different type.
         * @return a list of feature, randomly generated, and mutated.
         * @since 3.0
         */
        @JsStatic
        @JvmStatic
        fun <T : NakshaFeature> randomFeatures(count: Int, mutator: Fn1<T, NakshaFeature>): List<T> {
            require(count > 0)
            return (1..count).map {
                val f = randomFeature()
                mutator.call(f)
            }
        }

        /**
         * Creates a new random point feature.
         *
         * This features does have:
         * - A couple _(`0` to `4`)_ arbitrary random tags from the [adverbs] list.
         * - A name with [firstName][FIRST_NAME], [lastName][LAST_NAME], and optional [middleName][MIDDLE_NAME] as well [age][AGE].
         *
         * To allow searching, tags are added with the [first-][FIRST_NAME_TAG_PREFIX], [middle-][MIDDLE_NAME_TAG_PREFIX], and [last-name][LAST_NAME_TAG_PREFIX], as well as the [age][AGE_TAG_PREFIX].
         *
         * @param featureId the feature-id to be set, defaults to [PlatformUtil.randomString].
         * @param tagPossibility the possibility to add tags, defaults to `33%`.
         * @return a new random feature.
         * @since 3.0
         */
        @JsName("randomNakshaFeature")
        @JsStatic
        @JvmStatic
        @JvmOverloads
        fun randomFeature(featureId: String = PlatformUtil.randomString(), tagPossibility: Double = 0.33): NakshaFeature
            = randomFeature(featureId, tagPossibility) { it }

        /**
         * Creates a new random point feature.
         *
         * This features does have:
         * - A couple _(`0` to `4`)_ arbitrary random tags from the [adverbs] list.
         * - A name with [firstName][FIRST_NAME], [lastName][LAST_NAME], and optional [middleName][MIDDLE_NAME] as well [age][AGE].
         *
         * To allow searching, tags are added with the [first-][FIRST_NAME_TAG_PREFIX], [middle-][MIDDLE_NAME_TAG_PREFIX], and [last-name][LAST_NAME_TAG_PREFIX], as well as the [age][AGE_TAG_PREFIX].
         *
         * @param featureId the feature-id to be set, defaults to [PlatformUtil.randomString].
         * @param tagPossibility the possibility to add tags, defaults to `33%`.
         * @param mutator a function called with the random [NakshaFeature], which may mutate the features, and then return it, optionally as different type.
         * @return a new random feature.
         * @since 3.0
         */
        @JsStatic
        @JvmStatic
        @JvmOverloads
        fun <T : NakshaFeature> randomFeature(
            featureId: String = PlatformUtil.randomString(),
            tagPossibility: Double = 0.33,
            mutator: Fn1<T, NakshaFeature>
        ): T {
            val feature = NakshaFeature(featureId)
            val longitude = (Platform.random() * 360 - 180).roundToDecimal(3) // -180.0 to 180.0
            val latitude = (Platform.random() * 180 - 90).roundToDecimal(3) // -90 to 90.0
            feature.geometry = SpPoint(PointCoord(longitude, latitude, 0.0))

            val firstName = firstNames[(Platform.random() * (firstNames.size - 1)).toInt()]
            val lastName = lastNames[(Platform.random() * (lastNames.size - 1)).toInt()]
            val name: String
            val middleName: String?
            if (Platform.random() <= 0.1) { // 10% chance of middle name
                middleName = firstNames[(Platform.random() * (firstNames.size - 1)).toInt()]
                name = "$firstName $middleName-$lastName"
            } else {
                middleName = null
                name = "$firstName $lastName"
            }
            feature.properties[FIRST_NAME] = firstName
            if (middleName != null) {
                feature.properties[MIDDLE_NAME] = middleName
            }
            feature.properties[LAST_NAME] = lastName
            feature.properties[NAME] = name

            // We want a pyramid like distribution between 5/10 and 95/100.
            var maxAge = 5
            var age: Int
            do {
                maxAge += 5
                age = (Platform.random() * 95 + 5).toInt() // first around max-age is 10, next 15 aso.
            } while (age > maxAge)
            feature.properties[AGE] = age

            // x% to get tags
            if (Platform.random() <= tagPossibility) {
                val xyz = feature.properties.xyz
                val tags = TagList()
                // We add between 1 and 4 adverb tags.
                for (j in 0..3) {
                    var i = (Platform.random() * (adverbs.size - 1)).toInt()
                    while (true) {
                        val tag = adverbs[i]
                        if (!tags.contains(tag)) {
                            tags.add(tag)
                            break
                        }
                        i = (i + 1) % adverbs.size
                    }
                    // 50% chance to continue, therefore:
                    // - 33,0% to get one tag
                    // - 16,7% to get two tags
                    // -  8,3% to get three tags
                    // -  4,1% to get four tags
                    if (Platform.random() <= 0.5) { // can be 0 and 1
                        break
                    }
                }
                tags.add("$FIRST_NAME_TAG_PREFIX$firstName")
                if (middleName != null) {
                    tags.add("$MIDDLE_NAME_TAG_PREFIX$middleName")
                }
                tags.add("$LAST_NAME_TAG_PREFIX$lastName")
                tags.add("$AGE_TAG_PREFIX$age")
                xyz.tags = tags
            }
            return mutator.call(feature)
        }

        private fun Double.roundToDecimal(decimals: Int): Double {
            var dotAt = 1.0
            repeat(decimals) { dotAt *= 10 }
            val roundedValue = (this * dotAt).roundToInt()
            return roundedValue / dotAt
        }

        /**
         * Adverbs to be used
         * @since 3.0
         */
        @JsStatic
        @JvmField
        val adverbs: Array<String> = arrayOf(
            "abnormally",
            "absentmindedly",
            "accidentally",
            "acidly",
            "actually",
            "adventurously",
            "afterwards",
            "almost",
            "always",
            "angrily",
            "annually",
            "anxiously",
            "arrogantly",
            "awkwardly",
            "badly",
            "bashfully",
            "beautifully",
            "bitterly",
            "bleakly",
            "blindly",
            "blissfully",
            "boastfully",
            "boldly",
            "bravely",
            "briefly",
            "brightly",
            "briskly",
            "broadly",
            "busily",
            "calmly",
            "carefully",
            "carelessly",
            "cautiously",
            "certainly",
            "cheerfully",
            "clearly",
            "cleverly",
            "closely",
            "coaxingly",
            "colorfully",
            "commonly",
            "continually",
            "coolly",
            "correctly",
            "courageously",
            "crossly",
            "cruelly",
            "curiously",
            "daily",
            "daintily",
            "dearly",
            "deceivingly",
            "deeply",
            "defiantly",
            "deliberately",
            "delightfully",
            "diligently",
            "dimly",
            "doubtfully",
            "dreamily",
            "easily",
            "elegantly",
            "energetically",
            "enormously",
            "enthusiastically",
            "equally",
            "especially",
            "even",
            "evenly",
            "eventually",
            "exactly",
            "excitedly",
            "extremely",
            "fairly",
            "faithfully",
            "famously",
            "far",
            "fast",
            "fatally",
            "ferociously",
            "fervently",
            "fiercely",
            "fondly",
            "foolishly",
            "fortunately",
            "frankly",
            "frantically",
            "freely",
            "frenetically",
            "frightfully",
            "fully",
            "furiously",
            "generally",
            "generously",
            "gently",
            "gladly",
            "gleefully",
            "gracefully",
            "gratefully",
            "greatly",
            "greedily",
            "happily",
            "hastily",
            "healthily",
            "heavily",
            "helpfully",
            "helplessly",
            "highly",
            "honestly",
            "hopelessly",
            "hourly",
            "hungrily",
            "immediately",
            "innocently",
            "inquisitively",
            "instantly",
            "intensely",
            "intently",
            "interestingly",
            "inwardly",
            "irritably",
            "jaggedly",
            "jealously",
            "joshingly",
            "jovially",
            "joyfully",
            "joyously",
            "jubilantly",
            "judgementally",
            "justly",
            "keenly",
            "kiddingly",
            "kindheartedly",
            "kindly",
            "kissingly",
            "knavishly",
            "knottily",
            "knowingly",
            "knowledgeably",
            "kookily",
            "lazily",
            "lightly",
            "likely",
            "limply",
            "lively",
            "loftily",
            "longingly",
            "loosely",
            "loudly",
            "lovingly",
            "loyally",
            "luckily",
            "madly",
            "majestically",
            "meaningfully",
            "mechanically",
            "merrily",
            "miserably",
            "mockingly",
            "monthly",
            "more",
            "mortally",
            "mostly",
            "mysteriously",
            "naturally",
            "nearly",
            "neatly",
            "needily",
            "nervously",
            "never",
            "nicely",
            "noisily",
            "not",
            "obediently",
            "obnoxiously",
            "oddly",
            "offensively",
            "officially",
            "often",
            "only",
            "openly",
            "optimistically",
            "overconfidently",
            "owlishly",
            "painfully",
            "partially",
            "patiently",
            "perfectly",
            "physically",
            "playfully",
            "politely",
            "poorly",
            "positively",
            "potentially",
            "powerfully",
            "promptly",
            "properly",
            "punctually",
            "quaintly",
            "quarrelsomely",
            "queasily",
            "queerly",
            "questionably",
            "questioningly",
            "quickly",
            "quietly",
            "quirkily",
            "quizzically",
            "randomly",
            "rapidly",
            "rarely",
            "readily",
            "really",
            "reassuringly",
            "recklessly",
            "regularly",
            "reluctantly",
            "repeatedly",
            "reproachfully",
            "restfully",
            "righteously",
            "rightfully",
            "rigidly",
            "roughly",
            "rudely",
            "sadly",
            "safely",
            "scarcely",
            "scarily",
            "searchingly",
            "sedately",
            "seemingly",
            "seldom",
            "selfishly",
            "separately",
            "seriously",
            "shakily",
            "shamefully",
            "sharply",
            "sheepishly",
            "shrilly",
            "shyly",
            "silently",
            "sleepily",
            "slowly",
            "smoothly",
            "softly",
            "solemnly",
            "solidly",
            "sometimes",
            "soon",
            "speedily",
            "stealthily",
            "sternly",
            "strictly",
            "successfully",
            "suddenly",
            "surprisingly",
            "suspiciously",
            "sweetly",
            "swiftly",
            "sympathetically",
            "tenderly",
            "tensely",
            "terribly",
            "thankfully",
            "thoroughly",
            "thoughtfully",
            "tightly",
            "tomorrow",
            "too",
            "tremendously",
            "triumphantly",
            "truly",
            "truthfully",
            "ultimately",
            "unabashedly",
            "unaccountably",
            "unbearably",
            "unethically",
            "unexpectedly",
            "unfortunately",
            "unimpressively",
            "unnaturally",
            "unnecessarily",
            "upbeatly",
            "upliftingly",
            "uprightly",
            "upside-down",
            "upwardly",
            "urgently",
            "usefully",
            "uselessly",
            "usually",
            "utterly",
            "vacantly",
            "vaguely",
            "vainly",
            "valiantly",
            "vastly",
            "verbally",
            "very",
            "viciously",
            "victoriously",
            "violently",
            "virtually",
            "vivaciously",
            "voluntarily",
            "warmly",
            "weakly",
            "wearily",
            "well",
            "wetly",
            "wholly",
            "wildly",
            "willfully",
            "wisely",
            "woefully",
            "wonderfully",
            "worriedly",
            "wrongly",
            "yawningly",
            "yearly",
            "yearningly",
            "yesterday",
            "yieldingly",
            "youthfully",
            "zealously",
            "zestfully"
        )

        /**
         * The array with all the possible first- and middle-names.
         * @since 3.0
         */
        @JsStatic
        @JvmField
        val firstNames: Array<String> = arrayOf(
            "Alice", "Bob", "Charlie", "Daisy", "Edward", "Fiona", "George", "Hannah",
            "Isaac", "Julia", "Kevin", "Lily", "Matthew", "Nora", "Olivia", "Peter",
            "Quincy", "Rachel", "Simon", "Tina"
        )

        /**
         * The array with all the possible last-names.
         * @since 3.0
         */
        @JsStatic
        @JvmField
        val lastNames: Array<String> = arrayOf(
            "Anderson", "Baker", "Clark", "Davis", "Edwards", "Fisher", "Garcia",
            "Hernandez", "Irwin", "Johnson", "King", "Lopez", "Martinez", "Nelson",
            "Owens", "Perez", "Quinn", "Roberts", "Smith", "Taylor"
        )
    }
}
