package com.personal.pixelagent.network

import com.personal.pixelagent.data.local.SavedTextAlert
import com.personal.pixelagent.data.local.TriageTier
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

class HomeTextSearchTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val today = LocalDate.of(2026, 3, 8)
    private val alex = TextContact("local-key", "Alex Bell", mutableSetOf("+12025550101"))
    private val numbers = TextNumbers { if (it == "(202) 555-0101") "+12025550101" else null }
    private fun input(
        sender: String = "Alex", ref: String = "", day: String = "today", unread: Boolean = false,
        offset: Int = 0, count: Boolean = false, resolve: Boolean = false
    ) = buildJsonObject {
        put("sender", sender)
        put("contact_ref", ref)
        put("day", day)
        put("unread", unread)
        put("offset", offset)
        put("count_only", count)
        put("resolve_only", resolve)
    }
    private fun query(request: JsonObject = input()) = requireNotNull(TextQuery.parse(request, zone, today))
    private val start = query().start
    private fun message(body: String, seconds: Int = 10, unread: Boolean = true, sender: String = "(202) 555-0101") =
        ReceivedText(sender, body, start + seconds * 1000L, unread)
    private fun notice(
        body: String, seconds: Int = 10, name: String = "Alex Bell", cleared: Boolean = false,
        spam: Boolean = false, key: String = "thread"
    ) = SavedTextAlert(key, name, body, Json.encodeToString(listOf("Me/User: old reply", "$name: $body")),
        start + seconds * 1000L + 300, start + seconds * 1000L, if (spam) TriageTier.SPAM else TriageTier.URGENT, cleared)

    private open inner class Sources : TextSources {
        override fun policySecret() = ByteArray(32) { 42 }.toByteString()
        var people = listOf(alex)
        var inbox = emptyList<ReceivedText>()
        var multimedia = emptyList<ReceivedText>()
        var notices = emptyList<SavedTextAlert>()
        override suspend fun contacts() = people
        override suspend fun sms() = inbox
        override suspend fun mms() = multimedia
        override suspend fun alerts() = notices
        suspend fun search(request: JsonObject = input()) = query(request).runSearch(this, numbers)
    }
    private fun JsonObject.bodies() = getValue("items").jsonArray.map { it.jsonObject.string("body") }
    private fun JsonObject.choices() = this["candidates"]?.jsonArray.orEmpty().map { it.jsonObject }
    private fun JsonObject.withFlag(name: String, value: JsonElement = JsonPrimitive(true)) =
        JsonObject(this + (name to value))

    @Test fun imageRulesSurviveRenamesAndAnyUnchangedDirectoryIdentity() = runTest {
        val data = Sources()
        fun JsonObject.tags() = getValue("image_policy_refs").jsonArray.map { it.jsonPrimitive.content }
        val original = data.search(input(resolve = true))
        val keys = original.tags()
        assertEquals(2, keys.distinct().size)
        assertTrue(keys.all { it.matches(Regex("[0-9a-f]{64}")) })
        assertFalse(original.toString().contains("local-key"))
        assertFalse(original.toString().contains("+12025550101"))
        val renamed = TextContact("local-key", "Casey Lane", alex.phones)
        data.people = listOf(renamed)
        val discovery = data.search(input("Casey").withFlag("summary").withFlag("image_candidates"))
        assertNotEquals(original.string("contact_ref"), discovery.string("contact_ref"))
        assertEquals(keys, discovery.tags())
        val byPhone = TextContact("new", "Different", mutableSetOf("12025550101"))
        val byContact = TextContact("local-key", "Different", mutableSetOf("+12025550103"))
        val secret = data.policySecret()
        for (other in listOf(byPhone, byContact)) {
            assertEquals(1, keys.intersect(other.imagePolicyRefs(secret).toSet()).size)
        }
        assertTrue(keys.intersect(renamed.imagePolicyRefs(ByteArray(32) { 57 }.toByteString()).toSet()).isEmpty())
        assertFalse("image_policy_refs" in data.search(input("Casey")))
        assertFalse("image_policy_refs" in data.search(input("Casey").withFlag("summary")))
        assertFalse("image_policy_refs" in data.search(input("Mystery", resolve = true)))
    }

    @Test fun tooManyPolicyIdentitiesOrMissingSecretNeverYieldAnIncompleteList() = runTest {
        val data = Sources().apply {
            people = listOf(TextContact("key", "Taylor", (1..64).mapTo(mutableSetOf()) { "+120255501$it" }))
        }
        for (bad in listOf(data.search(input("Taylor", resolve = true)),
                data.search(input("Taylor").withFlag("thread").withFlag("image_candidates")),
                object : Sources() { override fun policySecret() = error("missing") }.search(input(resolve = true)))) {
            assertEquals("unavailable", bad.string("status"))
            assertTrue(bad.bodies().isEmpty())
            assertFalse("image_policy_refs" in bad)
        }
    }

    @Test fun validateRecapRequestsBeforeAnyProviderLookup() {
        val incomplete = listOf(input(count = true), input(resolve = true), input(offset = 1))
        for (flag in listOf("summary", "thread")) {
            for (bad in incomplete) assertNull(TextQuery.parse(bad.withFlag(flag), zone))
            for (bad in listOf(JsonNull, JsonPrimitive("true"), JsonPrimitive(1))) {
                assertNull(TextQuery.parse(input().withFlag(flag, bad), zone))
            }
        }
        for (bad in listOf(input(""), input(unread = true), input().withFlag("summary"))) {
            assertNull(TextQuery.parse(bad.withFlag("thread"), zone))
        }
        assertTrue(query(input("", alex.ref).withFlag("thread")).thread)
        assertTrue(query(input("", unread = true).withFlag("summary")).summary)
        assertFalse(query(input().withFlag("summary").withFlag("thread", JsonPrimitive(false))).thread)
        for (invalid in incomplete + listOf(input(""), input( "Alex", unread = true).withFlag("thread"))) {
            assertNull(TextQuery.parse(invalid.withFlag("summary").withFlag("image_context"), zone))
        }
        assertNull(TextQuery.parse(input().withFlag("image_context"), zone))
        assertNull(TextQuery.parse(input().withFlag("thread").withFlag("image_context", JsonPrimitive("true")), zone))
        assertTrue(query(input(unread = true).withFlag("summary").withFlag("image_context")).imageContext)
        assertTrue(query(input("", alex.ref).withFlag("thread").withFlag("image_context")).imageContext)
        val picture = input(alex.name, alex.ref).withFlag("summary").withFlag("image_context")
        val requested = picture.withFlag("image_input").withFlag("image_ref", JsonPrimitive("a".repeat(64)))
        assertTrue(query(requested).imageInput)
        assertTrue(query(picture.withFlag("image_candidates")).imageCandidates)
        assertNull(TextQuery.parse(requested.withFlag("image_candidates"), zone))
        assertNull(TextQuery.parse(picture.withFlag("image_input"), zone))
        assertNull(TextQuery.parse(picture.withFlag("image_ref", JsonPrimitive("a".repeat(64))), zone))
        assertNull(TextQuery.parse(requested.withFlag("contact_ref", JsonPrimitive("")), zone))
        assertNull(TextQuery.parse(requested.withFlag("image_context", JsonPrimitive(false)), zone))
        assertNull(TextQuery.parse(requested.withFlag("image_ref", JsonPrimitive("bad")), zone))
        assertFalse(query(picture).imageInput)
        assertNull(TextQuery.parse(picture.withFlag("image_input", JsonPrimitive("true")), zone))
        assertNull(TextQuery.parse(input().withFlag("thread").withFlag("image_input"), zone))
        for (bad in incomplete + listOf(input(""))) {
            assertNull(TextQuery.parse(bad.withFlag("summary").withFlag("image_context").withFlag("image_input"), zone))
            assertNull(TextQuery.parse(bad.withFlag("summary").withFlag("image_candidates"), zone))
        }
    }

    @Test fun noOlderPhotoOrLocalDescriptionsWhenTheRequestedPictureIsUnavailable() = runTest {
        val latest = PhotoSource.Mms(12)
        val older = PhotoSource.Mms(11)
        val request = input(alex.name, alex.ref).withFlag("summary").withFlag("image_context")
        var calls = 0
        val data = object : Sources() {
            override suspend fun photos(verified: List<PhotoSource>): Map<PhotoSource, List<MessagePhoto>> {
                val denied = MessagePhoto(jpeg = { calls++; throw SecurityException("private details") },
                    describe = { throw AssertionError("No local analysis expected") })
                val forbidden = MessagePhoto(jpeg = { throw AssertionError("Must not substitute older media") },
                    describe = { throw AssertionError("No local analysis expected") })
                return mapOf(latest to listOf(denied), older to listOf(forbidden))
            }
        }
        data.multimedia = listOf(message("", 3).copy(photoSource = latest),
            message("", 2).copy(photoSource = older))
        data.inbox = listOf(message("nearby", 5))
        val discovered = data.search(request.withFlag("image_candidates"))
        assertEquals(0, calls)
        val imageRef = discovered.getValue("items").jsonArray[1].jsonObject.getValue("image_ref")
        val result = data.search(request.withFlag("image_input").withFlag("image_ref", imageRef))
        assertEquals(1, calls)
        assertEquals(listOf("nearby", "", ""), result.bodies())
        assertEquals(JsonPrimitive(true), result["partial"])
        assertFalse(result.toString().contains("private details"))
        assertFalse(result.toString().contains("image_jpeg"))
        assertEquals(JsonPrimitive(""), result.getValue("items").jsonArray[1].jsonObject["image_context"])
    }

    @Test fun exactImageSelectionIsBoundToContactMessageAndAttachmentEvenWhenTheOrderChanges() = runTest {
        val old = PhotoSource.Mms(3)
        val later = PhotoSource.Mms(10)
        val opened = mutableListOf<String>()
        var id = "selected part"
        val data = object : Sources() {
            override suspend fun photos(verified: List<PhotoSource>): Map<PhotoSource, List<MessagePhoto>> {
                fun item(key: String) = MessagePhoto(key, jpeg = { opened.add(key); "/9j/2Q==" },
                    describe = { throw AssertionError("Discovery must not read an image") })
                return mapOf(old to listOf(item(id)), later to listOf(item("newest")))
            }
        }
        data.inbox = List(54) { message("text$it", it) }
        data.multimedia = listOf(message("", 3).copy(photoSource = old))
        val request = input(alex.name, alex.ref).withFlag("summary")
        val candidates = request.withFlag("image_candidates")
        assertFalse(data.search(candidates).toString().contains("image_ref"))
        val discovery = data.search(candidates.withFlag("image_context"))
        assertTrue(opened.isEmpty())
        assertFalse(discovery.toString().contains("image_context"))
        assertFalse(discovery.toString().contains("selected part"))
        val ref = discovery.getValue("items").jsonArray.map { it.jsonObject }
            .single { it.string("body") == "" }.getValue("image_ref")
        assertTrue(ref.jsonPrimitive.content.matches(Regex("[0-9a-f]{64}")))
        val selected = request.withFlag("image_context").withFlag("image_input").withFlag("image_ref", ref)
        data.multimedia += message("new picture", 61).copy(photoSource = later)
        val result = data.search(selected)
        assertFalse("image_policy_refs" in result)
        val returned = result.getValue("items").jsonArray.map { it.jsonObject }.single { "image_jpeg" in it }
        assertEquals(ref, returned["image_ref"])
        assertEquals("", returned.string("body"))
        assertEquals(listOf("selected part"), opened)
        assertFalse(data.search(selected.withFlag("unread")).toString().contains("image_jpeg"))
        assertFalse(data.search(selected.withFlag("sender", JsonPrimitive("Somebody else"))).toString().contains("image_jpeg"))
        id = "replaced part"
        assertFalse(data.search(selected).toString().contains("image_jpeg"))
        data.multimedia = data.multimedia.drop(1)
        assertFalse(data.search(selected).toString().contains("image_jpeg"))
        assertEquals(listOf("selected part"), opened)
    }

    @Test fun latestPhotoStaysWithNearbyMessagesAndExcludesOtherContactsAndDates() = runTest {
        val attachment = PhotoSource.Mms(12)
        var calls = 0
        val data = object : Sources() {
            override suspend fun photos(verified: List<PhotoSource>): Map<PhotoSource, List<MessagePhoto>> {
                assertEquals(listOf(attachment), verified)
                calls++
                return mapOf(attachment to listOf(MessagePhoto { "x".repeat(501) }))
            }
        }
        data.inbox = List(70) { message("text$it", it) }
        data.multimedia = listOf(message("", 20).copy(photoSource = attachment),
            message("", 40, sender = "+12025550102").copy(photoSource = PhotoSource.Mms(13)),
            message("", -1).copy(photoSource = PhotoSource.Mms(14)),
            message("", 30).copy(outgoing = true, photoSource = PhotoSource.Mms(15)))
        val incoming = input().withFlag("summary")
        assertEquals(30, data.search(incoming).bodies().size)
        assertEquals(0, calls)
        val result = data.search(incoming.withFlag("image_context"))
        assertEquals(1, calls)
        assertEquals("71", result.string("total"))
        assertEquals(30, result.bodies().size)
        assertTrue(result.bodies().containsAll(listOf("text21", "", "text19")))
        val photo = result.getValue("items").jsonArray.map { it.jsonObject }.single { it.string("body") == "" }
        assertEquals(480, photo.string("image_context").length)
    }

    @Test fun incomingSummaryKeepsUnreadFiltersWhileThreadRequiresAUniquePeer() = runTest {
        val data = Sources().apply {
            inbox = List(7) { message("in$it", seconds = it, unread = it > 1) } +
                message("out", 10).copy(outgoing = true) +
                message("other", 11, sender = "+12025550102").copy(outgoing = true)
        }
        val summary = data.search(input(unread = true).withFlag("summary"))
        assertEquals(listOf("in6", "in5", "in4", "in3", "in2"), summary.bodies())
        assertTrue(summary.getValue("items").jsonArray.none { "outgoing" in it.jsonObject })
        val ordinary = data.search()
        assertEquals("7", ordinary.string("total"))
        assertEquals(listOf("in6", "in5", "in4"), ordinary.bodies())
        assertEquals("out", data.search(input().withFlag("thread")).bodies().first())
        data.people += TextContact("other", "Alex Jones", mutableSetOf("+12025550102"))
        val ambiguous = data.search(input().withFlag("thread"))
        assertEquals("ambiguous", ambiguous.string("status"))
        assertTrue(ambiguous.bodies().isEmpty())
        assertFalse(ambiguous.toString().contains("other"))
    }

    @Test fun receivedNotificationNeverCancelsAnIdenticalSentBodyOrJoinsWrongThread() = runTest {
        val data = Sources().apply {
            inbox = listOf(message("yes", 7).copy(outgoing = true))
            notices = listOf(notice("yes", 7), notice("no", 8).copy(sender = "Family"),
                notice("mine", 9, name = "Me/User"), notice("them", 10).copy(
                    threadMessagesJson = """["Other: hello","Alex Bell: them"]"""))
        }
        val result = data.search(input().withFlag("thread"))
        assertEquals(listOf("yes", "yes"), result.bodies())
        assertEquals(setOf(true, false), result.getValue("items").jsonArray.map {
            it.jsonObject.getValue("outgoing").jsonPrimitive.boolean
        }.toSet())
    }

    @Test fun threadAndSummaryBoundBothCountAndBodySizeAndIndicatePartialCoverage() = runTest {
        for (mode in listOf("thread", "summary")) {
            val data = Sources().apply { inbox = List(32) { message("item$it", it) } }
            val request = input().withFlag(mode)
            val result = data.search(request)
            assertEquals("32", result.string("total"))
            assertEquals((31 downTo 2).map { "item$it" }, result.bodies())
            assertEquals("true", result.string("truncated"))
            assertEquals("true", result.string("partial"))
            data.inbox = listOf(message("a".repeat(498) + "🌻!"))
            val long = data.search(request)
            assertEquals("true", long.string("partial"))
            assertEquals("true", long.string("truncated"))
            assertEquals("a".repeat(498) + "…", long.bodies().single())
        }
    }

    @Test fun localDayIncludesMidnightNotNextDayAndHandlesBothClockChanges() = runTest {
        assertEquals(23 * 3600_000L, query().end - start)
        val fall = query(input(day = "2026-11-01"))
        assertEquals(25 * 3600_000L, fall.end - fall.start)
        assertEquals(start, query(input(day = "yesterday")).end)
        assertEquals(167 * 3600_000L, query(input(day = "recent")).end - query(input(day = "recent")).start)
        val data = Sources()
        data.inbox = listOf(message("past", -1), message("midnight", 0), message("next day", 23 * 3600))
        data.notices = listOf(notice("yesterday", -1).copy(postedAt = start + 10))
        val result = data.search()
        assertEquals(listOf("midnight"), result.bodies())
        assertEquals("12:00 AM", result.getValue("items").jsonArray.single().jsonObject.string("time"))
    }

    @Test fun firstNameMustBeUniqueAndAStaleReferenceNeverFallsBack() = runTest {
        val data = Sources()
        val result = data.search()
        assertEquals("ok", result.string("status"))
        assertEquals("0", result.string("total"))
        assertEquals("Alex Bell", result.string("name"))
        val ref = result.string("contact_ref")
        assertTrue(ref.matches(Regex("[0-9a-f]{64}")))
        assertFalse(result.toString().contains("local-key"))
        assertEquals("unknown", data.search(input("Al")).string("status"))
        data.people += TextContact("two", "Alex Cobb", mutableSetOf("+12025550102"))
        assertEquals("ambiguous", data.search().string("status"))
        assertEquals("ok", data.search(input("Alex Bell", ref)).string("status"))
        assertEquals("unknown", data.search(input("Alex Cobb", ref)).string("status"))
        data.people = listOf(TextContact("local-key", alex.name, mutableSetOf("+12025550103")))
        assertEquals("unknown", data.search(input("Alex Bell", ref)).string("status"))
        data.people += TextContact("other", "Sam", mutableSetOf("+12025550103"))
        assertEquals("ambiguous", data.search(input("Alex Bell")).string("status"))
    }

    @Test fun exactNamePartsAndNicknamesFindTheContactButDoNotChangeSenderAttribution() = runTest {
        val name = "José Michael O’Neal"
        val person = TextContact("key", name, alex.phones, mutableSetOf("Rex"))
        val data = Sources().apply {
            people = listOf(person)
            inbox = listOf(message("correct"))
            notices = listOf(notice("unverified author", name = "Rex"))
        }
        for (clue in listOf("Jose", "O'Neal", "Michael", "Rex", "rex oneal", "O'Neal Jose")) {
            val result = data.search(input(clue))
            assertEquals(clue, "ok", result.string("status"))
            assertEquals(name, result.string("name"))
            assertEquals(person.ref, result.string("contact_ref"))
            assertEquals(listOf("correct"), result.bodies())
        }
        assertEquals("unknown", data.search(input("Rex unrelated")).string("status"))
        assertEquals("unknown", data.search(input("R")).string("status"))
    }

    @Test fun aPartialNameOrSingleTypoOffersOnlyAChoiceAndRequiresRevalidation() = runTest {
        val data = Sources().apply { inbox = listOf(message("PRIVATE")) }
        for (clue in listOf("Ale", "Alex B", "Alec", "Alexa", "Bel")) {
            val result = data.search(input(clue))
            assertEquals(clue, "ambiguous", result.string("status"))
            assertTrue(result.bodies().isEmpty())
            assertFalse(result.toString().contains("PRIVATE"))
            assertFalse(result.toString().contains("+12025550101"))
            assertFalse(result.toString().contains("local-key"))
            val choice = result.choices().single()
            assertEquals(setOf("name", "contact_ref"), choice.keys)
            assertEquals(alex.name, choice.string("name"))
            assertEquals(alex.ref, choice.string("contact_ref"))
            assertEquals("unknown", data.search(input(clue, alex.ref)).string("status"))
        }
        assertEquals(listOf("PRIVATE"), data.search(input(alex.name, alex.ref)).bodies())
        data.people = listOf(TextContact("new", alex.name, alex.phones))
        val stale = data.search(input(alex.name, alex.ref))
        assertEquals("unknown", stale.string("status"))
        assertTrue(stale.bodies().isEmpty() && stale.choices().isEmpty())
    }

    @Test fun ambiguousNameOffersBoundedChoicesWithoutReadingEitherPersonsMessagesAloud() = runTest {
        val other = TextContact("two", "Casey Jones", mutableSetOf("+12025550102"), mutableSetOf("Alex"))
        val data = Sources().apply {
            people = listOf(other, alex)
            inbox = listOf(message("first"), message("second", sender = "+12025550102"))
        }
        val choices = data.search()
        assertEquals("ambiguous", choices.string("status"))
        assertTrue(choices.bodies().isEmpty())
        assertEquals(listOf(alex.name, other.name), choices.choices().map { it.string("name") })
        assertEquals(listOf("second"), data.search(input(other.name, other.ref)).bodies())
        data.people += listOf(TextContact("3", "Alex Three", mutableSetOf("+12025550103")),
            TextContact("4", "Alex Four", mutableSetOf("+12025550104")))
        val broad = data.search()
        assertEquals("ambiguous", broad.string("status"))
        assertTrue(broad.choices().isEmpty() && broad.bodies().isEmpty())
    }

    @Test fun identicalMirroredContactsAndOnlyThoseContactsCanBeConsolidated() = runTest {
        val mirror = TextContact("duplicate", "Alex Bell", alex.phones.toMutableSet(), mutableSetOf("Rex"))
        val data = Sources().apply {
            people = listOf(alex, mirror)
            inbox = listOf(message("correct"))
            notices = listOf(notice("also correct", 20))
        }
        val result = data.search()
        assertEquals(listOf("also correct", "correct"), result.bodies())
        data.people = data.people.reversed()
        assertEquals(result.string("contact_ref"), data.search(input("Rex")).string("contact_ref"))
        // A valid reference from either account remains usable while the records are identical.
        assertEquals("ok", data.search(input(alex.name, alex.ref)).string("status"))
        assertEquals("ok", data.search(input(mirror.name, mirror.ref)).string("status"))
        data.people = listOf(alex, TextContact("duplicate", alex.name, mutableSetOf("+12025550101", "+12025550333")))
        for (request in listOf(input(), input(alex.name, alex.ref), input("Alex ending in 0333"))) {
            val denied = data.search(request)
            assertEquals("ambiguous", denied.string("status"))
            assertTrue(denied.bodies().isEmpty() && denied.choices().isEmpty())
            assertFalse("needs_digits" in denied)
        }
    }

    @Test fun identicalDisplayNamesNarrowOnlyByAUniqueSuffixWithinThoseMatches() = runTest {
        val namesake = TextContact("two", alex.name, mutableSetOf("+12025550102"))
        val data = Sources().apply {
            people = listOf(alex, namesake, TextContact("3", "Casey Davis", mutableSetOf("+13035550102")))
            inbox = listOf(message("wrong"), message("right", sender = "+12025550102"),
                message("other name", sender = "+13035550102"))
        }
        val unresolved = data.search()
        assertEquals("ambiguous", unresolved.string("status"))
        assertTrue(unresolved.bodies().isEmpty() && unresolved.choices().isEmpty())
        assertTrue(unresolved.getValue("needs_digits").jsonPrimitive.boolean)
        assertFalse(unresolved.toString().contains("0102"))
        val resolved = data.search(input("Alex ending in 0102"))
        assertEquals(namesake.ref, resolved.string("contact_ref"))
        assertEquals(listOf("right"), resolved.bodies())
        for (wrong in listOf("ending in 0102", "Alex ending in 102", "Alex ending in 0103", "Taylor ending in 0102")) {
            assertEquals("unknown", data.search(input(wrong)).string("status"))
        }
        data.people += TextContact("same", alex.name, mutableSetOf("+14045550102"))
        val stillAmbiguous = data.search(input("Alex ending in 0102"))
        assertEquals("ambiguous", stillAmbiguous.string("status"))
        assertTrue(stillAmbiguous.bodies().isEmpty() && stillAmbiguous.choices().isEmpty())
        assertFalse("needs_digits" in stillAmbiguous)
    }

    @Test fun resolvingAContactNeverQueriesMessageSources() = runTest {
        val data = object : Sources() {
            override suspend fun sms(): List<ReceivedText> = errorIfQueried()
            override suspend fun mms(): List<ReceivedText> = errorIfQueried()
            override suspend fun alerts(): List<SavedTextAlert> = errorIfQueried()
            fun errorIfQueried(): Nothing = throw AssertionError("No message lookup expected")
        }
        val result = data.search(input(resolve = true))
        assertEquals("ok", result.string("status"))
        assertEquals(alex.ref, result.string("contact_ref"))
        assertTrue(result.bodies().isEmpty())
    }

    @Test fun inboxAndNotificationsMergeOnceAndRespectProviderReadState() = runTest {
        val data = Sources()
        data.inbox = listOf(message("again", 20), message("again", 22, unread = false),
            message("wrong area code", sender = "+14155550101"), message("blocked", 32))
        data.multimedia = listOf(message("MMS", 12, unread = false))
        data.notices = listOf(notice("again", 22), notice("again", 22), notice("blocked", 32, spam = true),
            notice("RCS", 40, cleared = true))
        val all = data.search()
        assertEquals("4", all.string("total"))
        assertEquals(listOf("RCS", "again", "again"), all.bodies())
        assertEquals(listOf("MMS"), data.search(input(offset = 3)).bodies())
        assertEquals(listOf("again"), data.search(input(unread = true)).bodies())
        assertEquals(listOf("MMS", "wrong area code"), data.search(input(sender = "", offset = 3)).bodies())
    }

    @Test fun groupTitleMentionsAndUnattributedHistoryDoNotImpersonateASender() = runTest {
        val data = Sources()
        data.notices = listOf(
            notice("Alex Bell", 4, name = "Pat").copy(sender = "Alex Bell"),
            notice("unknown", 5).copy(threadMessagesJson = "[]"),
            notice("missing date", 6).copy(latestMessageAt = null),
            notice("outgoing", 7, name = "Me/User").copy(sender = "Alex Bell"),
            notice("from Alex", 8).copy(sender = "Family")
        )
        assertEquals(listOf("from Alex"), data.search().bodies())
    }

    @Test fun countOnlyIsBodyFreeAndLongBodiesIndicateTruncation() = runTest {
        val data = Sources()
        data.inbox = listOf(message("secret".repeat(150)))
        val count = data.search(input(count = true))
        assertEquals("1", count.string("total"))
        assertTrue(count.bodies().isEmpty())
        assertFalse(count.toString().contains("secret"))
        val item = data.search().getValue("items").jsonArray.single().jsonObject
        assertEquals(500, item.string("body").length)
        assertEquals("true", item.string("truncated"))
    }

    @Test fun missingContactAccessDoesNotWidenScopeAndFailedProvidersAreExplicit() = runTest {
        val data = object : Sources() {
            override suspend fun contacts(): List<TextContact> = throw SecurityException()
            override suspend fun sms(): List<ReceivedText> = throw SecurityException()
            override suspend fun mms(): List<ReceivedText> = throw SecurityException()
        }
        assertEquals("permission", data.search().string("status"))
        assertEquals("permission", data.search(input(sender = "")).string("status"))
        data.notices = listOf(notice("visible"))
        val partial = data.search(input(sender = ""))
        assertEquals("true", partial.string("partial"))
        assertEquals(listOf("visible"), partial.bodies())
        assertTrue(data.search().bodies().isEmpty())
    }

    @Test fun sourcesStartIndependentlyAndTimeoutPreservesCompletedResults() = runTest {
        val started = mutableSetOf<String>()
        val barrier = CompletableDeferred<Unit>()
        suspend fun arrive(name: String) {
            started.add(name)
            if (started.size == 4) barrier.complete(Unit)
            barrier.await()
        }
        val data = object : Sources() {
            override suspend fun contacts(): List<TextContact> { arrive("contacts"); return people }
            override suspend fun sms(): List<ReceivedText> { arrive("sms"); return listOf(message("available")) }
            override suspend fun mms(): List<ReceivedText> { arrive("mms"); delay(10_000); return emptyList() }
            override suspend fun alerts(): List<SavedTextAlert> { arrive("alerts"); return emptyList() }
        }
        val result = data.search()
        assertEquals(4, started.size)
        assertEquals("true", result.string("partial"))
        assertEquals("unavailable", result.getValue("sources").jsonObject.string("mms"))
        assertEquals(listOf("available"), result.bodies())
    }

    @Test fun invalidFiltersNeverBecomeAnUnfilteredRead() {
        for (bad in listOf(input(" "), input(ref = "bad"), input(day = "2026-02-30"), input(offset = -1),
                input(day = "all"), JsonObject(input() - "sender"),
                JsonObject(input() + ("unread" to JsonPrimitive("true"))))) {
            assertNull(TextQuery.parse(bad, zone, today))
        }
    }
}
