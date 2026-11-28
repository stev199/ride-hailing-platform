package com.ridehailing.backend

import com.ridehailing.backend.auth.Identifiers
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.PasswordService
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.config.CancellationConfig
import com.ridehailing.backend.config.PromoCodeConfig
import com.ridehailing.backend.config.PromoConfig
import com.ridehailing.backend.config.SchedulingConfig
import com.ridehailing.backend.lengthInCodePoints
import com.ridehailing.backend.ledger.InMemoryLedgerStore
import com.ridehailing.backend.rides.ChatService
import com.ridehailing.backend.rides.InMemoryChatStore
import com.ridehailing.backend.rides.InMemoryRatingsStore
import com.ridehailing.backend.rides.InMemoryReportsStore
import com.ridehailing.backend.rides.InMemoryRideStore
import com.ridehailing.backend.rides.RatingsService
import com.ridehailing.backend.rides.Report
import com.ridehailing.backend.rides.Ride
import com.ridehailing.backend.rides.RideStatus
import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.math.nextUp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * D49 contract alignment. The OpenAPI request schemas must be generator-precise:
 * every schema-valid value must be accepted by the backend (Schemathesis
 * positive_data_acceptance / ST202) and every schema-invalid value must be
 * rejected with 4xx (negative_data_rejection). These tests prove the documented
 * constraints in docs/api/openapi.yaml are EXACTLY the enforced validation
 * rules, so the documented contract and the code cannot drift apart.
 */
class ContractAlignmentTest {

    @Suppress("UNCHECKED_CAST")
    private val rootSpec: Map<String, Any> by lazy {
        val candidates = listOf(File("../docs/api/openapi.yaml"), File("docs/api/openapi.yaml"))
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("openapi.yaml not found relative to ${File("").absolutePath}")
        Yaml().load(file.inputStream()) as Map<String, Any>
    }

    @Suppress("UNCHECKED_CAST")
    private val schemas: Map<String, Any> by lazy {
        val components = rootSpec["components"] as Map<String, Any>
        components["schemas"] as Map<String, Any>
    }

    @Suppress("UNCHECKED_CAST")
    private fun getQueryParam(path: String, name: String): Map<String, Any> {
        val op = ((rootSpec["paths"] as? Map<String, Any>)?.get(path) as? Map<String, Any>)
            ?.get("get") as? Map<String, Any> ?: fail("$path has no GET operation")
        val params = op["parameters"] as? List<Map<String, Any>> ?: fail("$path GET has no parameters")
        return params.firstOrNull { it["name"] == name }?.get("schema") as? Map<String, Any>
            ?: fail("$path GET parameter $name missing")
    }

    @Suppress("UNCHECKED_CAST")
    private fun prop(schema: String, name: String): Map<String, Any> {
        val props = schemas[schema]?.let { it as Map<String, Any> }?.get("properties") as? Map<String, Any>
            ?: fail("schema $schema has no properties")
        return props[name] as? Map<String, Any> ?: fail("$schema.$name missing in openapi.yaml")
    }

    private fun pattern(schema: String, name: String): Regex {
        val raw = prop(schema, name)["pattern"] as? String
            ?: fail("$schema.$name has no pattern - contract drift (D49)")
        return Regex(raw)
    }

    private fun int(schema: String, name: String, key: String): Int =
        (prop(schema, name)[key] as? Int) ?: fail("$schema.$name.$key missing")

    /** Backend ground truth for displayName (AuthService.register, D49 ASCII-trim). */
    private fun displayNameAccepted(raw: String): Boolean =
        raw.length in 2..64 &&
            raw.trim(' ', '\t', '\n', '\u000B', '\u000C', '\r').isNotEmpty()

    private val passwords = PasswordService()

    @Test
    fun `phone pattern mirrors digit-count normalization`() {
        val re = pattern("RegisterRequest", "phone")
        val separators = listOf("", "-", " ", " - ", "+", "()", ".")
        for (digits in 0..21) {
            val core = "9".repeat(digits)
            for (sep in separators) {
                val raw = if (core.isEmpty()) sep.padEnd(3, 'x') else core.chunked(3).joinToString(sep)
                val expected = digits in 8..15
                assertEquals(expected, re.matches(raw), "pattern mismatch for '$raw' ($digits digits)")
                assertEquals(expected, Identifiers.normalizePhone(raw) != null, "backend mismatch for '$raw'")
            }
        }
        // Unicode digits are not ASCII phone digits in either the schema or the backend.
        val arabicDigits = "٩٩٩٩٩٩٩٩"
        assertTrue(!re.matches(arabicDigits) && Identifiers.normalizePhone(arabicDigits) == null)
    }

    @Test
    fun `email pattern mirrors identifier validation`() {
        val re = pattern("RegisterRequest", "email")
        val good = listOf(
            "a@b", "user.name@host.io", "0@0.com", "a@b.c.d", "a b@x", "a@b. ",
            "x@y+z", "A@B.CO", ".a@b", "a@b..c",
        )
        val bad = listOf("", "@", "a@", "@b", "a@b.", "ab", "no-at-sign", "a@", "a@b@c", "a@b@c@")
        for (raw in good) {
            assertTrue(re.matches(raw), "schema must accept '$raw'")
            assertTrue(Identifiers.normalizeEmail(raw) != null, "backend must accept '$raw'")
        }
        for (raw in bad) {
            assertTrue(!re.matches(raw), "schema must reject '$raw'")
            assertEquals(null, Identifiers.normalizeEmail(raw), "backend must reject '$raw'")
        }
    }

    @Test
    fun `displayName constraints mirror validation`() {
        assertEquals(2, int("RegisterRequest", "displayName", "minLength"))
        assertEquals(64, int("RegisterRequest", "displayName", "maxLength"))
        val re = pattern("RegisterRequest", "displayName")
        val cases = mapOf(
            "ab" to true, "a b" to true, " a " to true, "  x  " to true, "  \t x " to true,
            "\u2028\u2028" to true,
            "a" to false, "" to false, " " to false, "   " to false, "\t\n" to false,
            "x".repeat(64) to true, "x".repeat(65) to false,
        )
        for ((raw, expected) in cases) {
            // Schema validity = minLength AND maxLength AND pattern. The pattern is an
            // UNANCHORED search ('[^ \t\n\v\f\r ]' = contains at least one non-ASCII-
            // whitespace char) - engine-proof across kotlin/python/ECMA regex semantics.
            val schemaValid = raw.length in 2..64 && re.containsMatchIn(raw)
            assertEquals(expected, schemaValid, "schema mismatch for '$raw'")
            assertEquals(expected, displayNameAccepted(raw), "backend mismatch for '$raw'")
        }
    }

    @Test
    fun `password bounds mirror policy`() {
        assertEquals(10, int("RegisterRequest", "password", "minLength"))
        assertEquals(128, int("RegisterRequest", "password", "maxLength"))
        for (len in listOf(0, 9, 10, 64, 128, 129, 200)) {
            val pw = "x".repeat(len)
            val documentedOk = len in 10..128
            assertEquals(documentedOk, passwords.policyViolation(pw) == null, "policy mismatch for length $len")
        }
    }

    @Test
    fun `locale is documented as a server-defaulted free string`() {
        for (s in listOf("RegisterRequest", "OtpRequest", "OtpVerify")) {
            val loc = prop(s, "locale")
            assertTrue(loc["type"].toString().contains("string"), "$s.locale type")
            assertTrue(!loc.containsKey("enum") && !loc.containsKey("pattern"), "$s.locale must not constrain values")
        }
    }

    @Test
    fun `otp displayName is unconstrained because the server falls back to Rider`() {
        val d = prop("OtpVerify", "displayName")
        assertTrue(!d.containsKey("minLength") && !d.containsKey("maxLength") && !d.containsKey("pattern"))
    }

    @Test
    fun `otp code is documented as 6 numeric digits`() {
        assertEquals(6, int("OtpVerify", "code", "minLength"))
        assertEquals(6, int("OtpVerify", "code", "maxLength"))
        val re = pattern("OtpVerify", "code")
        assertTrue(re.matches("123456"))
        assertTrue(!re.matches("12345"))
        assertTrue(!re.matches("12345a"))
    }

    @Test
    fun `optional request fields document null exactly as the DTOs treat it`() {
        // Nullable DTO fields accept JSON null (treated as absent) -> 2xx, so the
        // schema must also mark them nullable (ST201 negative_data_rejection).
        for ((s, p) in listOf(
            "RegisterRequest" to "phone", "RegisterRequest" to "email", "RegisterRequest" to "locale",
            "OtpRequest" to "locale", "OtpVerify" to "displayName", "OtpVerify" to "locale",
        )) {
            val type = prop(s, p)["type"].toString().replace(" ", "")
            assertTrue(type.contains("null") && type.contains("string"), "$s.$p must allow null")
        }
        // Non-nullable DTO fields reject JSON null with 400 -> schema stays type: string.
        for ((s, p) in listOf(
            "RegisterRequest" to "displayName", "RegisterRequest" to "password",
            "PasswordLoginRequest" to "identifier", "PasswordLoginRequest" to "password",
            "OtpRequest" to "channel", "OtpRequest" to "target",
            "OtpVerify" to "requestId", "OtpVerify" to "code",
            "RefreshRequest" to "refreshToken", "LogoutRequest" to "refreshToken",
        )) {
            assertEquals("string", prop(s, p)["type"], "$s.$p must not allow null (DTO is non-null)")
        }
        // anyOf branches must guard identifier non-nullness: {phone: null, email: null}
        // must be schema-INVALID (backend answers 400 identifier_required).
        @Suppress("UNCHECKED_CAST")
        val branches = (schemas["RegisterRequest"] as Map<String, Any>)["anyOf"] as List<Map<String, Any>>
        assertTrue(branches.size == 2, "RegisterRequest.anyOf must have exactly two branches")
        for (b in branches) {
            assertTrue(b.containsKey("required") && b.containsKey("properties"), "anyOf branches must type-guard their identifier (D49)")
        }
    }

    @Test
    fun `stored user phone shape is documented`() {
        val schema = prop("User", "phone")
        assertEquals(listOf("string", "null"), schema["type"])
        val re = pattern("User", "phone")
        assertTrue(re.matches("33123456789"))
        assertTrue(!re.matches("331234567890123456789"))
        assertTrue(!re.matches("331234 56789"))
    }

    @Test
    fun `admin create phone mirrors the enforced normalization - P1-CONTRACT ST202 fix`() {
        val register = pattern("RegisterRequest", "phone")
        val admin = pattern("AdminCreateUser", "phone")
        assertEquals(register.pattern, admin.pattern, "admin create enforces the same phone shape (AdminService.invalid_phone)")
        for (raw in listOf("33620000003", "00000000", "12345678", "1234567", "1234567890123456", "+33612345678", "336-12345678", "331234 56789")) {
            val expected = Identifiers.normalizePhone(raw) != null
            assertEquals(expected, admin.matches(raw), "AdminCreateUser.phone mismatch for '$raw'")
            assertEquals(expected, register.matches(raw), "register/admin pattern drift for '$raw'")
        }
    }

    @Test
    fun `admin patch locale is an enum of the server-supported set - P1-CONTRACT ST202 fix`() {
        val loc = prop("AdminPatchUser", "locale")
        val values = loc["enum"] as? List<*> ?: fail("AdminPatchUser.locale must be an enum (AdminService 400 invalid_locale)")
        assertEquals(setOf("en", "fr", "ar", null), values.toSet(), "patch supports en/fr/ar plus absent-null")
    }

    @Test
    fun `admin create email mirrors the enforced normalization - P1-CONTRACT round 2 ST202 fix`() {
        val register = pattern("RegisterRequest", "email")
        val admin = pattern("AdminCreateUser", "email")
        assertEquals(register.pattern, admin.pattern, "admin create enforces the same email shape (AdminService invalid_email)")
        for (raw in listOf("a@b", "user.name@host.io", "0@0.com", "", "@", "a@", "@b", "a@b.", "a@b@c")) {
            val expected = Identifiers.normalizeEmail(raw) != null
            assertEquals(expected, admin.matches(raw), "AdminCreateUser.email mismatch for '$raw'")
        }
    }

    @Test
    fun `channel patch priority is Int32-bounded and non-negative - P1-CONTRACT round 2 ST202 fix`() {
        val pr = prop("ChannelPatch", "priority")
        assertEquals(0, (pr["minimum"] as? Int) ?: (pr["minimum"] as? Long)?.toInt() ?: fail("ChannelPatch.priority.minimum missing"), "negative priority is 400 invalid_priority (D70)")
        assertEquals(2147483647, (pr["maximum"] as? Int) ?: (pr["maximum"] as? Long)?.toInt() ?: fail("ChannelPatch.priority.maximum missing"), "server parses Int32 - larger values break the body parser (invalid_body)")
    }

    @Test
    fun `login methods patch is schema-precise on empty bodies and channel keys - P1-CONTRACT ST202 fix`() {
        @Suppress("UNCHECKED_CAST")
        val schema = schemas["LoginMethodsPatch"] as? Map<String, Any> ?: fail("LoginMethodsPatch missing")
        assertEquals(1, schema["minProperties"], "an all-absent body must be schema-invalid: the server answers 400 empty_patch (D70)")
        @Suppress("UNCHECKED_CAST")
        val otp = (schema["properties"] as Map<String, Any>)["otpChannels"] as? Map<String, Any> ?: fail("otpChannels missing")
        @Suppress("UNCHECKED_CAST")
        val names = otp["propertyNames"] as? Map<String, Any> ?: fail("otpChannels must constrain keys via propertyNames (unknown_channel is 400)")
        @Suppress("UNCHECKED_CAST")
        val keys = names["enum"] as List<*>
        assertEquals(setOf("SMS", "TELEGRAM", "EMAIL", "WHATSAPP"), keys.toSet())
    }

    // ---------- P4-1 fare engine contract alignment ----------

    private fun numberOf(p: Map<String, Any>, field: String, schema: String): Double {
        val v = p[field] ?: fail("$schema.$field missing")
        return when (v) {
            is Int -> v.toDouble()
            is Long -> v.toDouble()
            is Double -> v
            else -> fail("$schema.$field must be a number, got $v")
        }
    }

    private fun numberBounds(schema: String, field: String): Pair<Double, Double> {
        val p = prop(schema, field)
        return numberOf(p, "minimum", schema) to numberOf(p, "maximum", schema)
    }

    @Test
    fun `fare estimate request mirrors the server coordinate and key validation`() {
        for (f in listOf("pickupLat", "pickupLon", "dropoffLat", "dropoffLon")) {
            val (min, max) = numberBounds("FareEstimateRequest", f)
            assertEquals(-180.0, min, "$f lower bound (server accepts +/-180 on both axes)")
            assertEquals(180.0, max, "$f upper bound")
        }
        val city = pattern("FareEstimateRequest", "city").pattern
        assertEquals(city, pattern("FareEstimateRequest", "rideType").pattern, "city and rideType share the kebab key shape")
        assertEquals(Regex(city).matches("monaco"), true)
        assertEquals(false, Regex(city).matches("Nice"), "uppercase keys are rejected (FareConfig CITY_KEY_RE)")
    }

    @Test
    fun `fare config schema mirrors FareConfig validation limits`() {
        // Map cardinality + key shapes (server: MAX_CITIES / MAX_RIDE_TYPES_PER_CITY / CITY_KEY_RE).
        @Suppress("UNCHECKED_CAST")
        val cities = (schemas["FareConfig"] as? Map<String, Any>)?.get("properties")?.let { it as Map<String, Any> }?.get("cities") as? Map<String, Any>
            ?: fail("FareConfig.cities missing")
        assertEquals(1, cities["minProperties"], "empty fares section is 400 invalid_fares (at least one city)")
        assertEquals(16, cities["maxProperties"], "device-cached bundle size guard (MAX_CITIES)")
        @Suppress("UNCHECKED_CAST")
        val names = cities["propertyNames"] as? Map<String, Any> ?: fail("city keys constrained via propertyNames")
        val cityRe = (names["pattern"] as? String) ?: fail("city key pattern missing")
        assertEquals(Regex(cityRe).matches("abc-12"), true)
        assertEquals(Regex(cityRe).matches("UPPER"), false)

        // Surge windows (server: multiplier in 1.0..5.0, hours 0..23, start==end disables).
        val (multMin, multMax) = numberBounds("SurgeWindow", "multiplier")
        assertEquals(1.0, multMin)
        assertEquals(5.0, multMax)
        for (h in listOf("startHourUtc", "endHourUtc")) {
            val (hmin, hmax) = numberBounds("SurgeWindow", h)
            assertEquals(0.0, hmin, "$h lower bound")
            assertEquals(23.0, hmax, "$h upper bound")
        }

        // Straight-line calibration (server: detour in 1.0..3.0, speed in (0..200]).
        val (detMin, detMax) = numberBounds("StraightLineCalibration", "detourFactor")
        assertEquals(1.0, detMin); assertEquals(3.0, detMax)
        @Suppress("UNCHECKED_CAST")
        val speed = prop("StraightLineCalibration", "assumedAvgSpeedKmh")
        // OAS 3.1 numeric exclusiveMinimum: strictly x > 0 (0 is invalid - division guard).
        val speedExcl = (speed["exclusiveMinimum"] as? Number)?.toDouble()
            ?: fail("speed exclusiveMinimum (numeric, OAS 3.1) missing")
        assertEquals(0.0, speedExcl, "speed 0 is invalid (division guard)")
        assertEquals(200.0, (speed["maximum"] as? Int)?.toDouble() ?: (speed["maximum"] as? Double) ?: fail("speed maximum missing"))
    }

    @Test
    fun `ride booking request mirrors the server validation (P4-2)`() {
        // Coordinates: same +/-180 bounds as the estimate endpoint (server: invalid_coordinates).
        for (f in listOf("pickupLat", "pickupLon", "dropoffLat", "dropoffLon")) {
            val (min, max) = numberBounds("RideCreateRequest", f)
            assertEquals(-180.0, min, "$f lower bound")
            assertEquals(180.0, max, "$f upper bound")
        }
        assertEquals(
            pattern("FareEstimateRequest", "city").pattern,
            pattern("RideCreateRequest", "city").pattern,
            "booking and estimate share the city key shape",
        )
        // Payment method enum mirrors the server acceptance set (P7-2: CASH + WALLET;
        // unknown methods stay payment_method_unavailable, metered+WALLET is 400).
        @Suppress("UNCHECKED_CAST")
        val pm = prop("RideCreateRequest", "paymentMethod")["enum"] as List<*>
        assertEquals(listOf("CASH", "WALLET"), pm)
        // Note length limit (server: note_too_long at >500).
        val note = prop("RideCreateRequest", "note")
        assertEquals(500, (note["maxLength"] as? Int) ?: (note["maxLength"] as? Long)?.toInt() ?: fail("note.maxLength missing"))
    }

    @Test
    fun `ride list pagination mirrors the server bounds (P4-2)`() {
        val (lmin, lmax) = numberBounds("RideListDto", "limit")
        assertEquals(1.0, lmin, "server: limit in 1..100 (invalid_pagination)")
        assertEquals(100.0, lmax)
        val omin = prop("RideListDto", "offset")["minimum"] as? Int ?: fail("offset.minimum missing")
        assertEquals(0, omin, "server: offset >= 0")
        // Round-12 ST202: the server parses offset with toIntOrNull() (Int32). The query
        // param AND the response echo must cap at Int32.MAX_VALUE, otherwise the generator
        // produces 9223372036854775808 - schema-valid but rejected 400 (violates the
        // D49 generator-precision rule).
        val echoMax = prop("RideListDto", "offset")["maximum"] as? Int ?: fail("offset.maximum missing")
        assertEquals(2147483647, echoMax, "server: offset parsed via toIntOrNull (Int32)")
        val paramMax = getQueryParam("/v1/rides", "offset")["maximum"] as? Int
            ?: fail("/v1/rides offset parameter maximum missing")
        assertEquals(2147483647, paramMax, "offset query param must cap at Int32 (server toIntOrNull)")
    }
    @Test
    fun `verification submit request mirrors the server field validation - P6-1`() {
        assertEquals(64, int("VerificationSubmitRequest", "licenseNumber", "maxLength"))
        assertEquals(32, int("VerificationSubmitRequest", "vehiclePlate", "maxLength"))
        @Suppress("UNCHECKED_CAST")
        val docs = prop("VerificationSubmitRequest", "declaredDocs")
        assertEquals(1, docs["minItems"])
        assertEquals(16, docs["maxItems"])
        @Suppress("UNCHECKED_CAST")
        val item = docs["items"] as? Map<String, Any> ?: fail("declaredDocs.items missing")
        assertEquals(64, item["maxLength"])
    }

    @Test
    fun `verification reject reason mirrors the server 1 to 512 bound - P6-1`() {
        assertEquals(1, int("VerificationRejectRequest", "reason", "minLength"))
        assertEquals(512, int("VerificationRejectRequest", "reason", "maxLength"))
    }

    @Test
    fun `verification queue limit mirrors the server 1 to 200 clamp - P6-1`() {
        assertEquals(200, getQueryParam("/v1/admin/verification", "limit")["maximum"])
        assertEquals(50, getQueryParam("/v1/admin/verification", "limit")["default"])
        assertEquals(200, int("AdminVerificationList", "limit", "maximum"))
    }

    // ---------- P7-6 promo config contract alignment (round-34) ----------

    /**
     * The promo code item schema is an INLINE object inside PromoConfigSection (no
     * named component), so the codes items are navigated by hand. Every documented
     * bound must equal the PromoConfig.validationErrors rule (D49): schema-valid
     * accepted, schema-invalid rejected with 400 invalid_promos - the single write
     * path keeps the store in-bounds so GET can never echo schema-invalid config.
     */
    @Suppress("UNCHECKED_CAST")
    private val promoCodeProps: Map<String, Any> by lazy {
        val section = schemas["PromoConfigSection"] as? Map<String, Any> ?: fail("PromoConfigSection missing")
        val codes = (section["properties"] as Map<String, Any>)["codes"] as? Map<String, Any>
            ?: fail("PromoConfigSection.codes missing")
        assertEquals(50, codes["maxItems"], "server: MAX_CODES 50")
        val item = codes["items"] as? Map<String, Any> ?: fail("codes.items missing")
        item["properties"] as? Map<String, Any> ?: fail("codes.items.properties missing")
    }

    /**
     * The promo items carry ONE matching if/then per kind inside an allOf (round-35
     * structure; round-30 added the AMOUNT branch, round-35 the PERCENT one): the
     * kind-conditional server rules must be documented per kind exactly. `kind` is
     * required + enum [PERCENT, AMOUNT], so each branch is exact.
     */
    @Suppress("UNCHECKED_CAST")
    private fun promoKindBranch(kind: String): Map<String, Any> {
        val item = ((schemas["PromoConfigSection"] as Map<String, Any>)["properties"] as Map<String, Any>)["codes"]
            .let { (it as Map<String, Any>)["items"] as Map<String, Any> }
        val branches = item["allOf"] as? List<Map<String, Any>>
            ?: fail("codes.items.allOf (kind-conditional promo if/then branches) missing")
        return branches.firstOrNull { b ->
            val cond = b["if"] as? Map<String, Any>
            val k = (cond?.get("properties") as? Map<String, Any>)?.get("kind") as? Map<String, Any>
            (k?.get("const") as? String) == kind
        } ?: fail("codes.items.allOf has no if/then branch for kind $kind")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `promo bounds mirror the PromoConfig server validation - round-34`() {
        // perUserLimit 1..1000 (round-33: the schema maximum is enforced server-side).
        val perUser = promoCodeProps["perUserLimit"] as? Map<String, Any> ?: fail("perUserLimit missing")
        assertEquals(1, perUser["minimum"], "server: perUserLimit >= 1")
        assertEquals(1000, perUser["maximum"], "server: perUserLimit <= 1000")
        // value: the AMOUNT money cap is the wallet 1e18, documented inline exactly
        // like the round-24c wallet bodies and equal to PromoCodeConfig.MONEY_CAP.
        val value = promoCodeProps["value"] as? Map<String, Any> ?: fail("value missing")
        val valueMax = (value["maximum"] as? Long) ?: (value["maximum"] as? Int)?.toLong()
            ?: fail("value.maximum missing - contract drift (the server caps AMOUNT at 1e18)")
        assertEquals(PromoCodeConfig.MONEY_CAP, valueMax, "schema value cap must equal the server MONEY_CAP")
        // currency: maxLength 12 for ALL kinds - both on the shared property and in
        // the AMOUNT if/then (which only adds the minLength-1 requirement).
        val currency = promoCodeProps["currency"] as? Map<String, Any> ?: fail("currency missing")
        assertEquals(listOf("string", "null"), currency["type"], "currency is nullable in every kind")
        assertEquals(12, currency["maxLength"], "server: currency <= 12 chars for ALL promo kinds")
        val thenCurrency = (promoKindBranch("AMOUNT")["then"] as Map<String, Any>)["properties"]
            .let { (it as Map<String, Any>)["currency"] as? Map<String, Any> }
            ?: fail("AMOUNT then.currency missing")
        assertEquals(12, thenCurrency["maxLength"], "AMOUNT if/then keeps the 12-char bound")
        assertEquals(1, thenCurrency["minLength"], "AMOUNT if/then requires a non-empty currency")

        // Server-side mirror: PromoConfig.validationErrors flips EXACTLY at the
        // documented edges (schema-valid accepted, schema-invalid rejected).
        val base = PromoCodeConfig(
            code = "PINS34", kind = PromoCodeConfig.KIND_PERCENT, value = 10.0,
            validUntilEpochSec = 2_000_000_000L,
        )
        for (limit in 1..1000) {
            assertTrue(base.copy(perUserLimit = limit).validationErrors().isEmpty(), "perUserLimit $limit must be schema-valid AND accepted")
        }
        assertTrue(base.copy(perUserLimit = 1001).validationErrors().isNotEmpty(), "perUserLimit 1001 is schema-invalid AND rejected")
        assertTrue(base.copy(currency = "ABCDEFGHIJKL").validationErrors().isEmpty(), "12-char currency is schema-valid AND accepted")
        assertTrue(base.copy(currency = "ABCDEFGHIJKLM").validationErrors().isNotEmpty(), "13-char currency is schema-invalid AND rejected")
        // The AMOUNT cap on value: at the documented maximum, accepted; beyond -> rejected.
        val amountAtCap = PromoCodeConfig.MONEY_CAP.toDouble()
        assertTrue(
            base.copy(kind = PromoCodeConfig.KIND_AMOUNT, value = amountAtCap, currency = "PTS").validationErrors().isEmpty(),
            "AMOUNT value 1e18 (the schema maximum) is accepted",
        )
        assertTrue(
            base.copy(kind = PromoCodeConfig.KIND_AMOUNT, value = amountAtCap.nextUp(), currency = "PTS").validationErrors().isNotEmpty(),
            "the next double above the schema maximum is rejected (1e18 + 1.0 rounds back to the cap)",
        )
    }

    /**
     * Round-35 pin: the two remaining promo drifts are documented = enforced.
     * - PERCENT value cap (server: 0 < value <= 100, kind-conditional since round-30)
     *   as a matching if/then next to the AMOUNT one;
     * - the AMOUNT blank-rule (server isNullOrBlank) as the engine-proof whitespace
     *   pattern (DECISIONS D49, the displayName rule) on the if/then currency.
     * Both directions are pinned: schema-valid accepted, schema-invalid rejected.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `promo percent cap and currency whitespace pattern mirror the server - round-35`() {
        val base = PromoCodeConfig(
            code = "PINS35", kind = PromoCodeConfig.KIND_PERCENT, value = 10.0,
            validUntilEpochSec = 2_000_000_000L,
        )
        // PERCENT branch: value { type: number, exclusiveMinimum: 0, maximum: 100 }.
        val percentThen = promoKindBranch("PERCENT")["then"] as? Map<String, Any>
            ?: fail("codes.items.allOf[PERCENT].then (PERCENT value cap if/then) missing")
        val percentValue = (percentThen["properties"] as Map<String, Any>)["value"] as? Map<String, Any>
            ?: fail("PERCENT then.value missing")
        assertEquals(100.0, numberOf(percentValue, "maximum", "PromoConfigSection"), "server: PERCENT value <= 100 (100 itself is accepted)")
        val percentMin = (percentValue["exclusiveMinimum"] as? Number)?.toDouble()
            ?: fail("PERCENT then.value.exclusiveMinimum (numeric, OAS 3.1) missing")
        assertEquals(0.0, percentMin, "server rejects PERCENT value 0 and negatives (value <= 0.0)")
        for (v in listOf(1.0, 50.0, 99.999, 100.0)) {
            assertTrue(base.copy(value = v).validationErrors().isEmpty(), "PERCENT value $v is schema-valid AND accepted")
        }
        for (v in listOf(0.0, -1.0, 100.0.nextUp(), 150.0, 1e18)) {
            assertTrue(base.copy(value = v).validationErrors().isNotEmpty(), "PERCENT value $v is schema-invalid AND rejected")
        }

        // AMOUNT branch: the if/then currency carries the whitespace pattern.
        val thenCurrency = (promoKindBranch("AMOUNT")["then"] as Map<String, Any>)["properties"]
            .let { (it as Map<String, Any>)["currency"] as? Map<String, Any> }
            ?: fail("AMOUNT then.currency missing")
        val wsPattern = thenCurrency["pattern"] as? String
            ?: fail("AMOUNT if/then currency has no pattern - contract drift (the server blank-rule is undocumented)")
        val wsRe = Regex(wsPattern)
        assertTrue(!wsRe.containsMatchIn("   "), "whitespace-only currency is schema-invalid (unanchored search semantics)")
        assertTrue(wsRe.containsMatchIn("P"), "1-char currency stays schema-valid")
        assertTrue(wsRe.containsMatchIn("A B"), "whitespace AROUND non-blank content stays schema-valid")
        // The SHARED currency stays pattern-free: PERCENT is length-only server-side
        // (round-34), so "   " on a PERCENT code is schema-valid AND accepted - a
        // shared pattern would flip that into a ST201 negative_data_rejection.
        val sharedCurrency = promoCodeProps["currency"] as? Map<String, Any> ?: fail("currency missing")
        assertTrue(!sharedCurrency.containsKey("pattern"), "the SHARED currency must stay pattern-free (PERCENT has no blank rule)")
        val amountBase = base.copy(kind = PromoCodeConfig.KIND_AMOUNT, value = 500.0)
        assertTrue(amountBase.copy(currency = "P").validationErrors().isEmpty(), "1-char AMOUNT currency is schema-valid AND accepted")
        assertTrue(amountBase.copy(currency = "   ").validationErrors().isNotEmpty(), "whitespace-only AMOUNT currency is schema-invalid AND rejected")
        assertTrue(amountBase.copy(currency = "A B").validationErrors().isEmpty(), "spaced AMOUNT currency is schema-valid AND accepted")
        assertTrue(base.copy(currency = "   ").validationErrors().isEmpty(), "PERCENT + whitespace-only currency is schema-valid AND accepted (length-only rule)")
    }

    /**
     * P8-1 pin: the CancellationConfigSection bounds equal the CancellationConfig
     * server rules (documented = enforced, D49) - the single write path keeps the
     * store in-bounds so GET can never echo an out-of-bounds value.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `cancellation section bounds mirror the CancellationConfig server validation - P8-1`() {
        val section = schemas["CancellationConfigSection"] as? Map<String, Any> ?: fail("CancellationConfigSection missing")
        val props = section["properties"] as? Map<String, Any> ?: fail("CancellationConfigSection.properties missing")
        assertEquals(
            listOf("freeCancelWindowSec", "riderReasons", "driverReasons"),
            section["required"],
            "all three keys are schema-required (presence-strict decode, promos codes pattern)",
        )
        assertEquals(false, section["additionalProperties"], "additionalProperties false = unknown section keys are schema violations (documented = enforced)")

        val window = props["freeCancelWindowSec"] as? Map<String, Any> ?: fail("freeCancelWindowSec missing")
        assertEquals(0, window["minimum"], "server: freeCancelWindowSec >= 0 (minimum 0)")

        for (name in listOf("riderReasons", "driverReasons")) {
            val list = props[name] as? Map<String, Any> ?: fail("$name missing")
            assertEquals(20, list["maxItems"], "server: $name at most 20 reasons")
            val item = list["items"] as? Map<String, Any> ?: fail("$name.items missing")
            assertEquals(2, item["minLength"], "server: each reason >= 2 chars")
            assertEquals(120, item["maxLength"], "server: each reason <= 120 chars")
        }

        // Server-side mirror: validationErrors flips EXACTLY at the documented edges
        // (schema-valid accepted, schema-invalid rejected with 400 invalid_cancellation).
        val base = CancellationConfig()
        assertTrue(base.validationErrors().isEmpty(), "the bootstrap default is schema-valid")
        assertTrue(base.copy(freeCancelWindowSec = -1).validationErrors().isNotEmpty(), "freeCancelWindowSec -1 is schema-invalid AND rejected")
        assertTrue(base.copy(freeCancelWindowSec = 0).validationErrors().isEmpty(), "window 0 (minimum) is schema-valid AND accepted")
        val atBound = List(20) { i -> "reason-$i" }
        assertTrue(base.copy(riderReasons = atBound, driverReasons = atBound).validationErrors().isEmpty(), "20-entry catalogs (maxItems) are schema-valid AND accepted")
        assertTrue(base.copy(riderReasons = List(21) { i -> "reason-$i" }).validationErrors().isNotEmpty(), "21 rider reasons is schema-invalid AND rejected")
        assertTrue(base.copy(driverReasons = listOf("x")).validationErrors().isNotEmpty(), "1-char driver reason (minLength 2) is schema-invalid AND rejected")
        assertTrue(base.copy(riderReasons = listOf("a".repeat(121))).validationErrors().isNotEmpty(), "121-char rider reason (maxLength 120) is schema-invalid AND rejected")
        assertTrue(base.copy(riderReasons = listOf("a".repeat(120))).validationErrors().isEmpty(), "120-char rider reason is schema-valid AND accepted")
    }

    /**
     * P8-3 pin: the SchedulingConfigSection bounds equal the SchedulingConfig
     * server rules (documented = enforced, D49) - the single write path keeps the
     * store in-bounds so GET can never echo an out-of-bounds value; the scheduled-
     * ride paths document the verbatim error codes; the config bundle description
     * enumerates the scheduling section.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `scheduling section bounds mirror the SchedulingConfig server validation - P8-3`() {
        val section = schemas["SchedulingConfigSection"] as? Map<String, Any> ?: fail("SchedulingConfigSection missing")
        val props = section["properties"] as? Map<String, Any> ?: fail("SchedulingConfigSection.properties missing")
        assertEquals(
            listOf("minLeadTimeSec", "maxHorizonDays", "dispatchLeadTimeSec", "maxAttempts"),
            section["required"],
            "all four keys are schema-required (presence-strict decode, cancellation pattern)",
        )
        assertEquals(false, section["additionalProperties"], "additionalProperties false = unknown section keys are schema violations (documented = enforced)")

        fun bounds(name: String): Pair<Int, Int> {
            val p = props[name] as? Map<String, Any> ?: fail("$name missing")
            val min = (p["minimum"] as? Number)?.toInt() ?: fail("$name.minimum missing")
            val max = (p["maximum"] as? Number)?.toInt() ?: fail("$name.maximum missing")
            return min to max
        }
        assertEquals(60 to 86400, bounds("minLeadTimeSec"), "server: minLeadTimeSec 60..86400")
        assertEquals(1 to 30, bounds("maxHorizonDays"), "server: maxHorizonDays 1..30")
        assertEquals(60 to 86400, bounds("dispatchLeadTimeSec"), "server: dispatchLeadTimeSec 60..86400")
        assertEquals(1 to 20, bounds("maxAttempts"), "server: maxAttempts 1..20")

        // Server-side mirror: validationErrors flips EXACTLY at the documented edges
        // (schema-valid accepted, schema-invalid rejected with 400 invalid_scheduling).
        val base = SchedulingConfig()
        assertTrue(base.validationErrors().isEmpty(), "the bootstrap default is schema-valid")
        assertTrue(base.copy(minLeadTimeSec = 59).validationErrors().isNotEmpty(), "minLeadTimeSec 59 is schema-invalid AND rejected")
        assertTrue(base.copy(minLeadTimeSec = 60).validationErrors().isEmpty(), "minLeadTimeSec 60 (minimum) is schema-valid AND accepted")
        assertTrue(base.copy(minLeadTimeSec = 86401).validationErrors().isNotEmpty(), "minLeadTimeSec 86401 is schema-invalid AND rejected")
        assertTrue(base.copy(maxHorizonDays = 0).validationErrors().isNotEmpty(), "maxHorizonDays 0 is schema-invalid AND rejected")
        assertTrue(base.copy(maxHorizonDays = 31).validationErrors().isNotEmpty(), "maxHorizonDays 31 is schema-invalid AND rejected")
        assertTrue(base.copy(dispatchLeadTimeSec = 59).validationErrors().isNotEmpty(), "dispatchLeadTimeSec 59 is schema-invalid AND rejected")
        assertTrue(base.copy(dispatchLeadTimeSec = 86401).validationErrors().isNotEmpty(), "dispatchLeadTimeSec 86401 is schema-invalid AND rejected")
        assertTrue(base.copy(maxAttempts = 0).validationErrors().isNotEmpty(), "maxAttempts 0 is schema-invalid AND rejected")
        assertTrue(base.copy(maxAttempts = 21).validationErrors().isNotEmpty(), "maxAttempts 21 is schema-invalid AND rejected")
        assertTrue(base.copy(maxAttempts = 20).validationErrors().isEmpty(), "maxAttempts 20 (maximum) is schema-valid AND accepted")

        // Scheduled-ride surface: the paths exist with the right methods and the
        // error codes are documented verbatim (the routes answer exactly these).
        val paths = rootSpec["paths"] as? Map<String, Any> ?: fail("paths missing")
        val create = paths["/v1/scheduled-rides"] as? Map<String, Any> ?: fail("/v1/scheduled-rides missing")
        assertTrue(create.containsKey("get") && create.containsKey("post"), "GET (list) + POST (create) documented")
        val createDesc = (create["post"] as? Map<String, Any>)?.get("description") as? String ?: ""
        for (code in listOf("scheduled_too_soon", "scheduled_too_far", "booking_role_required")) {
            assertTrue(createDesc.contains(code), "POST /v1/scheduled-rides documents $code verbatim")
        }
        val detail = paths["/v1/scheduled-rides/{id}"] as? Map<String, Any> ?: fail("/v1/scheduled-rides/{id} missing")
        assertTrue(detail.containsKey("get") && detail.containsKey("patch"), "GET (detail) + PATCH (reschedule) documented")
        val patchDesc = (detail["patch"] as? Map<String, Any>)?.get("description") as? String ?: ""
        assertTrue(patchDesc.contains("scheduled_not_editable"), "PATCH documents scheduled_not_editable verbatim")
        val cancel = paths["/v1/scheduled-rides/{id}/cancel"] as? Map<String, Any> ?: fail("cancel path missing")
        val cancelDesc = (cancel["post"] as? Map<String, Any>)?.get("description") as? String ?: ""
        assertTrue(cancelDesc.contains("scheduled_not_cancellable"), "cancel documents scheduled_not_cancellable verbatim")
        assertTrue(cancelDesc.contains("Fee-free"), "the fee-free-before-dispatch rule is documented")

        // The admin scheduling config PATCH documents the 400 (invalid_scheduling).
        val schedPatch = ((paths["/v1/admin/config/scheduling"] as? Map<String, Any>)?.get("patch") as? Map<String, Any>)
            ?: fail("/v1/admin/config/scheduling PATCH missing")
        val schedPatchResponses = schedPatch["responses"] as? Map<String, Any> ?: fail("scheduling PATCH responses missing")
        assertTrue(schedPatchResponses.containsKey("400"), "the scheduling PATCH documents the 400")

        // The /v1/config bundle component enumerates the scheduling section.
        val bundleConfig = prop("ConfigBundle", "config")
        val bundleDesc = bundleConfig["description"] as? String ?: fail("ConfigBundle.config.description missing")
        assertTrue(bundleDesc.contains("scheduling"), "the canonical payload enumerates the scheduling section")
    }

    /**
     * P8-4 pin: the RiderLimitsConfigSection bounds equal the RiderLimitsConfig
     * server rules (documented = enforced, D49); the booking path documents the
     * 409 concurrent_limit_reached (plus the pre-existing promo_limit_reached
     * gap closed in the same response entry); the config bundle description
     * enumerates the riderLimits section.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `rider limits bounds mirror the RiderLimitsConfig server validation - P8-4`() {
        val section = schemas["RiderLimitsConfigSection"] as? Map<String, Any> ?: fail("RiderLimitsConfigSection missing")
        val props = section["properties"] as? Map<String, Any> ?: fail("RiderLimitsConfigSection.properties missing")
        assertEquals(listOf("maxConcurrentTrips"), section["required"], "the key is schema-required (presence-strict decode, scheduling pattern)")
        assertEquals(false, section["additionalProperties"], "additionalProperties false = unknown section keys are schema violations (documented = enforced)")

        fun bounds(name: String): Pair<Int, Int> {
            val p = props[name] as? Map<String, Any> ?: fail("$name missing")
            val min = (p["minimum"] as? Number)?.toInt() ?: fail("$name.minimum missing")
            val max = (p["maximum"] as? Number)?.toInt() ?: fail("$name.maximum missing")
            return min to max
        }
        assertEquals(1 to 10, bounds("maxConcurrentTrips"), "server: maxConcurrentTrips 1..10")

        // Server-side mirror: validationErrors flips EXACTLY at the documented edges
        // (schema-valid accepted, schema-invalid rejected with 400 invalid_rider_limits).
        val base = com.ridehailing.backend.config.RiderLimitsConfig()
        assertTrue(base.validationErrors().isEmpty(), "the bootstrap default is schema-valid")
        assertTrue(base.copy(maxConcurrentTrips = 0).validationErrors().isNotEmpty(), "maxConcurrentTrips 0 is schema-invalid AND rejected")
        assertTrue(base.copy(maxConcurrentTrips = 1).validationErrors().isEmpty(), "maxConcurrentTrips 1 (minimum) is schema-valid AND accepted")
        assertTrue(base.copy(maxConcurrentTrips = 10).validationErrors().isEmpty(), "maxConcurrentTrips 10 (maximum) is schema-valid AND accepted")
        assertTrue(base.copy(maxConcurrentTrips = 11).validationErrors().isNotEmpty(), "maxConcurrentTrips 11 is schema-invalid AND rejected")

        // Booking surface: the 409 conflict is documented verbatim on POST /v1/rides.
        val paths = rootSpec["paths"] as? Map<String, Any> ?: fail("paths missing")
        val book = paths["/v1/rides"] as? Map<String, Any> ?: fail("/v1/rides missing")
        assertTrue(book.containsKey("post"), "POST (bookRide) documented")
        val bookDesc = (book["post"] as? Map<String, Any>)?.get("description") as? String ?: ""
        assertTrue(bookDesc.contains("concurrent_limit_reached"), "POST /v1/rides documents concurrent_limit_reached verbatim")
        val bookResponses = (book["post"] as? Map<String, Any>)?.get("responses") as? Map<String, Any>
            ?: fail("POST /v1/rides responses missing")
        assertTrue(bookResponses.containsKey("409"), "POST /v1/rides documents the 409 (promo + concurrent limits)")

        // The admin rider-limits config PATCH documents the 400 (invalid_rider_limits).
        val limitsPatch = ((paths["/v1/admin/config/rider-limits"] as? Map<String, Any>)?.get("patch") as? Map<String, Any>)
            ?: fail("/v1/admin/config/rider-limits PATCH missing")
        val limitsPatchResponses = limitsPatch["responses"] as? Map<String, Any> ?: fail("rider-limits PATCH responses missing")
        assertTrue(limitsPatchResponses.containsKey("400"), "the rider-limits PATCH documents the 400")

        // The /v1/config bundle component enumerates the riderLimits section.
        val bundleDesc = (prop("ConfigBundle", "config")["description"] as? String)
            ?: fail("ConfigBundle.config.description missing")
        assertTrue(bundleDesc.contains("riderLimits"), "the canonical payload enumerates the riderLimits section")
    }

    /**
     * P8-1 pin: the shared cancel path documents the 400/409 codes and the
     * CancelRequest 200-char cap; the /v1/config bundle component carries the
     * cancellation section (the CanonicalConfigDto equivalent); the admin
     * cancellation PATCH documents invalid_cancellation.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `cancel codes, CancelRequest cap and the bundle cancellation section - P8-1`() {
        // CancelRequest.reason: the 200-char per-request cap (trim happens server-side).
        assertEquals(200, int("CancelRequest", "reason", "maxLength"), "server: reason trimmed then capped at 200 chars (cancel_reason_too_long)")

        // The 400/409 codes are documented on the shared cancel path (rider AND driver
        // flows ride the same POST /v1/rides/{id}/cancel registration).
        val op = ((rootSpec["paths"] as? Map<String, Any>)?.get("/v1/rides/{id}/cancel") as? Map<String, Any>)
            ?.get("post") as? Map<String, Any> ?: fail("/v1/rides/{id}/cancel POST missing")
        val responses = op["responses"] as? Map<String, Any> ?: fail("cancel responses missing")
        for (code in listOf("400", "409")) {
            assertTrue(responses.containsKey(code), "$code must be documented on the cancel path (cancel_reason_* / cancel_not_allowed)")
        }
        val desc = op["description"] as? String ?: fail("cancel description missing")
        for (code in listOf("cancel_reason_not_allowed", "cancel_reason_required", "cancel_reason_too_long", "cancel_not_allowed")) {
            assertTrue(desc.contains(code), "the cancel path description documents $code verbatim")
        }
        // The optional-body contract: rider = optional, driver = always sends {reason}.
        assertTrue(desc.contains("OPTIONAL"), "the rider body is optional; the driver reason rule is documented in the description")

        // The /v1/config bundle component carries the cancellation section (the
        // CanonicalConfigDto equivalent: the canonical JSON string aggregates it).
        val bundleConfig = prop("ConfigBundle", "config")
        val bundleDesc = bundleConfig["description"] as? String ?: fail("ConfigBundle.config.description missing")
        assertTrue(bundleDesc.contains("cancellation"), "the canonical payload enumerates the cancellation section")

        // Admin section path: GET/PATCH with the documented invalid_cancellation 400.
        val patch = ((rootSpec["paths"] as? Map<String, Any>)?.get("/v1/admin/config/cancellation") as? Map<String, Any>)
            ?.get("patch") as? Map<String, Any> ?: fail("/v1/admin/config/cancellation PATCH missing")
        val patchResponses = patch["responses"] as? Map<String, Any> ?: fail("cancellation PATCH responses missing")
        assertTrue(patchResponses.containsKey("400"), "invalid_cancellation 400 documented")
        assertTrue((patch["description"] as? String ?: "").contains("invalid_cancellation"), "invalid_cancellation documented verbatim")
        assertTrue(patchResponses.containsKey("415"), "415 mirrors the other config sections")
    }

    /**
     * Round-36c pin: duplicate promo codes. JSON Schema cannot express per-field
     * uniqueness, so:
     * - whole-item duplicates are schema-INVALID via uniqueItems on the codes array;
     * - distinct-object duplicate-code documents stay schema-valid and the PATCH
     *   answers the DOCUMENTED 409 duplicate_promo_code (ST202-compatible: 409 is
     *   in the accepted status set, 400 is not - case Mot8It).
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `promo code uniqueness - uniqueItems documented + 409 duplicate_promo_code - round-36c`() {
        val codesProp = ((schemas["PromoConfigSection"] as Map<String, Any>)["properties"] as Map<String, Any>)["codes"]
            as? Map<String, Any> ?: fail("PromoConfigSection.codes missing")
        assertEquals(true, codesProp["uniqueItems"], "whole-item duplicates are schema-invalid (uniqueItems)")

        val patch = ((rootSpec["paths"] as? Map<String, Any>)?.get("/v1/admin/config/promos") as? Map<String, Any>)
            ?.get("patch") as? Map<String, Any> ?: fail("/v1/admin/config/promos PATCH missing")
        val responses = patch["responses"] as? Map<String, Any> ?: fail("PATCH responses missing")
        assertTrue(responses.containsKey("409"), "409 duplicate_promo_code must be documented on the PATCH path")

        // Server mirror: validationErrors reports each duplicated code exactly once.
        val dupes = listOf(
            PromoCodeConfig(code = "DUP", kind = PromoCodeConfig.KIND_PERCENT, value = 10.0, validUntilEpochSec = 2_000_000_000L),
            PromoCodeConfig(code = "DUP", kind = PromoCodeConfig.KIND_PERCENT, value = 20.0, validUntilEpochSec = 2_000_000_000L),
        )
        val errs = PromoConfig(dupes).validationErrors()
        assertEquals(
            listOf("codes: duplicate code DUP"),
            errs.filter { it.startsWith("codes: duplicate") },
            "each duplicated code value is reported exactly once",
        )
    }

    // ---------- P8-2 ratings/tips/reports contract alignment ----------

    /**
     * Server ground truth for the P8-2 pins: a [RatingsService] over a COMPLETED
     * CASH ride (the only rateable status). Fresh fixture per success edge (one
     * rating per rater per ride).
     */
    private fun ratingsFixture(): Triple<RatingsService, String, User> {
        val store = InMemoryRideStore()
        fun user(role: Role) = User(
            id = Ids.newId(), phone = "+33612345678", email = null, passwordHash = null,
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        val rider = user(Role.RIDER)
        val driver = user(Role.DRIVER)
        val ride = Ride(
            id = Ids.newId(), riderId = rider.id, driverId = driver.id, city = "monaco",
            rideType = "standard", status = RideStatus.COMPLETED, paymentMethod = "CASH", note = null,
            pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
            pickupName = null, dropoffName = null, quoteJson = "{}", quoteSignature = "",
            quoteAmountMinor = 1000, quoteCurrency = "EUR", quoteMode = "upfront_locked",
            quoteMeteredCapMinor = 0, quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 1,
            cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
        )
        store.insert(ride)
        val svc = RatingsService(
            rides = store, ratings = InMemoryRatingsStore(), reports = InMemoryReportsStore(),
            ledger = InMemoryLedgerStore(),
        )
        return Triple(svc, ride.id, rider)
    }

    /**
     * P8-2 pin: the RatingRequest/ReportRequest/AdminResolveReport bounds equal the
     * server validation (documented = enforced, D49) with the round-37 CODE-POINT
     * notes on the documented length bounds, and the tipMinor cap equals the wallet
     * MONEY_AMOUNT_CAP (the round-24c 1e18 money bound).
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `rating and report request bounds mirror the server validation - P8-2`() {
        assertEquals(1, int("RatingRequest", "stars", "minimum"), "server: invalid_stars below 1")
        assertEquals(5, int("RatingRequest", "stars", "maximum"), "server: invalid_stars above 5")
        val comment = prop("RatingRequest", "comment")
        assertEquals(listOf("string", "null"), comment["type"], "comment is nullable (blank folds to null server-side)")
        assertEquals(200, comment["maxLength"], "server: comment_too_long at >200 CODE POINTS")
        val tip = prop("RatingRequest", "tipMinor")
        assertEquals(0L, (tip["minimum"] as? Long) ?: (tip["minimum"] as? Int)?.toLong() ?: fail("tipMinor.minimum missing"))
        assertEquals(
            1_000_000_000_000_000_000L,
            (tip["maximum"] as? Long) ?: (tip["maximum"] as? Int)?.toLong() ?: fail("tipMinor.maximum missing"),
            "tipMinor caps at the wallet 1e18 money bound (invalid_tip beyond)",
        )
        assertTrue(
            ((schemas["RatingRequest"] as? Map<String, Any>)?.get("description") ?: "").toString().contains("CODE POINTS"),
            "the RatingRequest documents the round-37 code-point rule",
        )
        assertEquals(
            listOf("LOST_ITEM", "ISSUE", "OTHER"),
            prop("ReportRequest", "category")["enum"] as List<*>,
            "server: invalid_category outside the enum",
        )
        assertEquals(1, int("ReportRequest", "description", "minLength"), "server: description_required")
        assertEquals(500, int("ReportRequest", "description", "maxLength"), "server: description_too_long at >500 code points")
        assertEquals(1, int("AdminResolveReport", "resolution", "minLength"), "server: resolution_required")
        assertEquals(500, int("AdminResolveReport", "resolution", "maxLength"), "server: resolution_too_long at >500 code points")

        // Server-side mirror: the service flips EXACTLY at the documented edges.
        val (svc, rideId, rider) = ratingsFixture()
        assertEquals(
            RatingsService.RateResult.Error(400, "invalid_stars"),
            svc.rateRide(rider, rideId, 0, null),
            "stars 0 is schema-invalid AND rejected",
        )
        val (svc1, rideId1, rider1) = ratingsFixture()
        assertEquals(
            RatingsService.RateResult.Error(400, "invalid_stars"),
            svc1.rateRide(rider1, rideId1, 6, null),
            "stars 6 is schema-invalid AND rejected",
        )
        val cp200 = "\uD83D\uDE00".repeat(200)
        val cp201 = "\uD83D\uDE00".repeat(201)
        assertTrue(cp200.lengthInCodePoints() == 200 && cp200.length == 400, "fixture: 200 cp = 400 UTF-16 units")
        assertTrue(
            svc.rateRide(rider, rideId, 5, cp200) is RatingsService.RateResult.Rated,
            "200 code points accepted (a UTF-16 .length check would refuse 400 units)",
        )
        val (svc2, rideId2, rider2) = ratingsFixture()
        assertEquals(
            RatingsService.RateResult.Error(400, "comment_too_long"),
            svc2.rateRide(rider2, rideId2, 5, cp201),
            "201 code points is schema-invalid AND rejected",
        )
        val (svc3, rideId3, rider3) = ratingsFixture()
        assertTrue(
            svc3.rateRide(rider3, rideId3, 5, null, com.ridehailing.backend.wallet.MONEY_AMOUNT_CAP)
                is RatingsService.RateResult.Rated,
            "the documented tipMinor maximum is accepted",
        )
        val (svc4, rideId4, rider4) = ratingsFixture()
        assertEquals(
            RatingsService.RateResult.Error(400, "invalid_tip"),
            svc4.rateRide(rider4, rideId4, 5, null, com.ridehailing.backend.wallet.MONEY_AMOUNT_CAP + 1),
            "beyond the cap is schema-invalid AND rejected",
        )
        val cp500 = "\uD83D\uDE00".repeat(500)
        val cp501 = "\uD83D\uDE00".repeat(501)
        assertTrue(
            svc.reportRide(rider, rideId, Report.CATEGORY_LOST_ITEM, cp500) is RatingsService.ReportResult.Reported,
            "500 code points accepted",
        )
        assertEquals(
            RatingsService.ReportResult.Error(400, "description_too_long"),
            svc.reportRide(rider, rideId, Report.CATEGORY_LOST_ITEM, cp501),
            "501 code points is schema-invalid AND rejected",
        )
    }

    /**
     * P8-5a pin: the chat contract mirrors the server validation (documented =
     * enforced, D49): ChatSend.body 1..500 code points = chat_empty/chat_too_long;
     * ChatMessage.senderRole is the RIDER|DRIVER participant enum (admins read,
     * never send); seq >= 1; the transcript pull bounds equal the service cap.
     * Server-side mirror: a [ChatService] over an ACTIVE ride flips exactly at the
     * documented edges (terminal 409, empty/501-cp 400).
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `chat bounds mirror the server validation - P8-5a`() {
        assertEquals(1, int("ChatSend", "body", "minLength"), "server: chat_empty")
        assertEquals(500, int("ChatSend", "body", "maxLength"), "server: chat_too_long at >500 code points")
        assertTrue(
            ((schemas["ChatSend"] as? Map<String, Any>)?.get("description") ?: "").toString().contains("CODE POINTS"),
            "the ChatSend documents the round-37 code-point rule",
        )
        assertEquals(
            listOf("RIDER", "DRIVER"),
            prop("ChatMessage", "senderRole")["enum"] as List<*>,
            "participants only - admins read, never send",
        )
        val seqMin = prop("ChatMessage", "seq")["minimum"]
        assertEquals(
            1L,
            (seqMin as? Long) ?: (seqMin as? Int)?.toLong() ?: fail("ChatMessage.seq.minimum missing"),
            "the sync cursor starts at 1",
        )
        assertEquals(1, int("ChatTranscript", "limit", "minimum"), "server: invalid_pagination below 1")
        assertEquals(500, int("ChatTranscript", "limit", "maximum"), "server: transcript pull cap")
        val afterMin = prop("ChatTranscript", "after")["minimum"]
        assertEquals(
            0L,
            (afterMin as? Long) ?: (afterMin as? Int)?.toLong() ?: fail("ChatTranscript.after.minimum missing"),
            "after >= 0 (the incremental pull cursor)",
        )

        // Server-side mirror: the service flips EXACTLY at the documented edges.
        val store = InMemoryRideStore()
        fun user(role: Role) = User(
            id = Ids.newId(), phone = "+33612345678", email = null, passwordHash = null,
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        val rider = user(Role.RIDER)
        val driver = user(Role.DRIVER)
        val ride = Ride(
            id = Ids.newId(), riderId = rider.id, driverId = driver.id, city = "monaco",
            rideType = "standard", status = RideStatus.ACCEPTED, paymentMethod = "CASH", note = null,
            pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
            pickupName = null, dropoffName = null, quoteJson = "{}", quoteSignature = "",
            quoteAmountMinor = 1000, quoteCurrency = "EUR", quoteMode = "upfront_locked",
            quoteMeteredCapMinor = 0, quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 1,
            cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
        )
        store.insert(ride)
        val svc = ChatService(rides = store, chat = InMemoryChatStore())
        assertTrue(svc.send(rider, ride.id, "\uD83D\uDE00".repeat(500)) is ChatService.SendResult.Sent, "500 code points accepted")
        assertEquals(ChatService.SendResult.Error(400, "chat_too_long"), svc.send(rider, ride.id, "\uD83D\uDE00".repeat(501)))
        assertEquals(ChatService.SendResult.Error(400, "chat_empty"), svc.send(rider, ride.id, "   "))
        assertEquals(ChatService.SendResult.Error(403, "not_your_ride"), svc.send(user(Role.RIDER), ride.id, "hi"))
        val admin = user(Role.ADMIN_SUPER)
        assertEquals(ChatService.SendResult.Error(403, "not_your_ride"), svc.send(admin, ride.id, "hi"))
        store.updateStatus(ride.id, RideStatus.COMPLETED, nowEpochSec = 1)
        assertEquals(ChatService.SendResult.Error(409, "chat_not_allowed"), svc.send(rider, ride.id, "hi"))
        // The transcript stays readable on the terminal ride (history, not a send path).
        assertTrue(svc.canRead(rider, ride.id) == true)
    }

    /**
     * P8-5c pin: the pickup-PIN contract mirrors the server gate - StartPin.pin and
     * RideDto.riderPickupPin are 6-digit strings; riderPickupPin is additive
     * nullable (rider-only: the driver DTO NEVER carries it - the driver PRESENTS
     * the pin back at start). The service-side gate behavior (400 pin_required /
     * 403 pin_invalid / verified stamp) is pinned in DriverDispatchTest.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `pickup pin contract mirrors the server gate - P8-5c`() {
        assertEquals("^[0-9]{6}$", prop("StartPin", "pin")["pattern"], "the presented pin is a 6-digit string")
        val riderPin = prop("RideDto", "riderPickupPin")
        assertEquals("^[0-9]{6}$", riderPin["pattern"], "riderPickupPin mirrors the format")
        assertEquals(listOf("string", "null"), riderPin["type"], "riderPickupPin is additive nullable")
        assertTrue(
            ((schemas["RideDto"] as? Map<String, Any>)?.get("properties") as? Map<String, Any>)
                ?.get("riderPickupPin").let { (it as? Map<String, Any>)?.get("description") }
                .toString().contains("RIDER-ONLY"),
            "the schema documents the rider-only disclosure rule",
        )
    }

    /**
     * P8-2 pin: the ride GET component carries the additive nullable myRating
     * (anyOf [MyRating, null] - the server ALWAYS emits the key, null when unrated),
     * and the RatingSummary documents avg [number, null] + count >= 0.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `ride GET gains myRating (additive nullable) and the summary documents avg null - P8-2`() {
        val my = prop("RideDto", "myRating")
        val branches = my["anyOf"] as? List<Map<String, Any>>
            ?: fail("RideDto.myRating must be anyOf [MyRating, null] (additive nullable)")
        assertEquals(
            "#/components/schemas/MyRating",
            branches.firstOrNull { it.containsKey("\$ref") }?.get("\$ref") as? String,
        )
        assertTrue(
            branches.any { it["type"] == "null" },
            "myRating documents the null arm (the server always emits the key, null when unrated)",
        )
        @Suppress("UNCHECKED_CAST")
        val myProps = (schemas["MyRating"] as Map<String, Any>)["properties"] as Map<String, Any>
        assertEquals(listOf("string", "null"), (myProps["comment"] as Map<String, Any>)["type"])
        assertTrue((myProps["tipMinor"] as Map<String, Any>).containsKey("minimum"), "tipMinor >= 0 documented")
        @Suppress("UNCHECKED_CAST")
        val summaryProps = (schemas["RatingSummary"] as Map<String, Any>)["properties"] as Map<String, Any>
        assertEquals(
            listOf("number", "null"),
            (summaryProps["avg"] as Map<String, Any>)["type"],
            "avg null when the user has no ratings (documented)",
        )
        assertEquals(0, summaryProps["count"]?.let { (it as Map<String, Any>)["minimum"] }, "count >= 0")
    }

    /**
     * P8-2 pin: the rating/report/resolve paths document the verbatim error codes
     * and the admin queue rides the support-center RBAC (REPORTS_READ/WRITE).
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `rating and report paths document the verbatim codes and the queue RBAC - P8-2`() {
        val rating = ((rootSpec["paths"] as Map<String, Any>)["/v1/rides/{id}/rating"] as Map<String, Any>)
            .get("post") as? Map<String, Any> ?: fail("/v1/rides/{id}/rating POST missing")
        val ratingResponses = rating["responses"] as? Map<String, Any> ?: fail("rating responses missing")
        for (code in listOf("400", "403", "404", "409")) {
            assertTrue(ratingResponses.containsKey(code), "$code must be documented on the rating path")
        }
        val ratingDesc = rating["description"] as? String ?: fail("rating description missing")
        for (code in listOf("invalid_stars", "comment_too_long", "invalid_tip", "already_rated", "rating_not_allowed", "not_your_ride", "ride.tip", "already_rated")) {
            assertTrue(ratingDesc.contains(code), "the rating path documents $code verbatim")
        }
        val report = ((rootSpec["paths"] as Map<String, Any>)["/v1/rides/{id}/report"] as Map<String, Any>)
            .get("post") as? Map<String, Any> ?: fail("/v1/rides/{id}/report POST missing")
        val reportDesc = report["description"] as? String ?: fail("report description missing")
        for (code in listOf("report_not_allowed", "invalid_category", "description_required", "description_too_long", "not_your_ride")) {
            assertTrue(reportDesc.contains(code), "the report path documents $code verbatim")
        }
        val resolve = ((rootSpec["paths"] as Map<String, Any>)["/v1/admin/reports/{id}/resolve"] as Map<String, Any>)
            .get("post") as? Map<String, Any> ?: fail("/v1/admin/reports/{id}/resolve POST missing")
        val resolveResponses = resolve["responses"] as? Map<String, Any> ?: fail("resolve responses missing")
        for (code in listOf("400", "404", "409")) {
            assertTrue(resolveResponses.containsKey(code), "$code must be documented on the resolve path")
        }
        val resolveDesc = resolve["description"] as? String ?: fail("resolve description missing")
        for (code in listOf("resolution_required", "resolution_too_long", "already_resolved", "REPORTS_WRITE", "report.resolved")) {
            assertTrue(resolveDesc.contains(code), "the resolve path documents $code verbatim")
        }
        val queue = ((rootSpec["paths"] as Map<String, Any>)["/v1/admin/reports"] as Map<String, Any>)
            .get("get") as? Map<String, Any> ?: fail("/v1/admin/reports GET missing")
        assertTrue(
            (queue["description"] as? String ?: "").contains("REPORTS_READ"),
            "the queue path documents the REPORTS_READ RBAC choice",
        )
        // Tip semantics + the one-rating-per-rater rule are documented (spec "rating, tip").
        assertTrue(ratingDesc.contains("ONE rating per rater per ride"), "the uniqueness rule is documented")
        assertTrue(ratingDesc.contains("commission-free"), "the tip is documented commission-free")
        assertTrue(ratingDesc.contains("IMMEDIATE"), "the tip posts immediately (no pending state)")
    }
}


