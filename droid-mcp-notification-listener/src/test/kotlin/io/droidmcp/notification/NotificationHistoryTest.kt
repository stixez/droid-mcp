package io.droidmcp.notification

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class NotificationHistoryTest {

    @TempDir
    lateinit var dir: File

    private val context: Context by lazy {
        mockk { every { noBackupFilesDir } returns dir; every { packageName } returns "io.host" }
    }

    @BeforeEach
    fun reset() = NotificationStore.clearForTest()

    @AfterEach
    fun stop() {
        NotificationHistory.stop(context)
        NotificationStore.clearForTest()
    }

    private fun entry(key: String, at: Long, pkg: String = "com.a", text: String? = "text $key") =
        PastNotification(key, pkg, "Title", text, null, at)

    private fun post(key: String, text: String, pkg: String = "com.a", ongoing: Boolean = false, flags: Int = 0, visibility: Int = 0) {
        val n = mockk<Notification>()
        n.flags = flags
        n.visibility = visibility
        val sbn = mockk<StatusBarNotification> { every { this@mockk.key } returns key; every { notification } returns n }
        NotificationHistory.record(sbn, event(key, text, pkg, ongoing))
        NotificationHistory.awaitWrites()
    }

    private fun event(key: String, text: String, pkg: String, ongoing: Boolean) = NotificationEvent(
        key = key, packageName = pkg, title = "T", text = text, bigText = null, subText = null, tickerText = null,
        category = null, channelId = null, groupKey = null, isOngoing = ongoing, isClearable = true, legacyPriority = 0,
        channelImportance = -1, postedAt = System.currentTimeMillis(), `when` = 0, hasReplyAction = false, actionLabels = emptyList(),
    )

    @Test
    fun `off until started, and stopping deletes everything`() {
        post("before", "hello")
        assertThat(NotificationHistory.list()).isNull()
        NotificationHistory.start(context)
        post("a", "hello")
        assertThat(NotificationHistory.list()!!.map { it.key }).containsExactly("a")
        assertThat(dir.listFiles()).hasLength(1)
        NotificationHistory.stop(context)
        assertThat(NotificationHistory.list()).isNull()
        assertThat(dir.listFiles()).isEmpty()
    }

    @Test
    fun `stopping deletes what an earlier run left`() {
        File(dir, "notification-history.jsonl").writeText("{}")
        NotificationHistory.stop(context)
        assertThat(dir.listFiles()).isEmpty()
    }

    @Test
    fun `stopping deletes a rewrite that was cut short too`() {
        val unfinished = File(dir, "notification-history.jsonl.tmp")
        unfinished.writeText("{}")
        NotificationHistory.stop(context)
        assertThat(unfinished.exists()).isFalse()
        NotificationHistory.start(context)
        unfinished.writeText("{}")
        NotificationHistory.stop(context)
        assertThat(unfinished.exists()).isFalse()
    }

    @Test
    fun `starting deletes what expired while the app wasn't running`() {
        val file = File(dir, "notification-history.jsonl")
        HistoryFile(file, { 1_000 }).add(entry("old", 1_000))
        assertThat(file.readText()).contains("old")
        NotificationHistory.start(context)
        NotificationHistory.awaitWrites()
        assertThat(file.readText()).doesNotContain("old")
    }

    @Test
    fun `a malformed notification doesn't stop the others`() {
        fun show(key: String, postTime: Long, broken: Boolean) {
            val n = mockk<Notification>()
            if (broken) n.extras = mockk<Bundle> { every { getInt(any<String>()) } throws IllegalStateException("bad parcel") }
            val sbn = mockk<StatusBarNotification> {
                every { this@mockk.key } returns key
                every { this@mockk.postTime } returns postTime
                every { notification } returns n
            }
            NotificationStore.put(sbn, event(key, "hello", "com.a", ongoing = false))
        }
        show("broken", 1, broken = true)
        show("fine", 2, broken = false)
        NotificationHistory.start(context)
        NotificationHistory.awaitWrites()
        assertThat(NotificationHistory.list()!!.map { it.key }).containsExactly("fine")
    }

    @Test
    fun `says which ones still show`() {
        val text = "text a"
        fun kept(at: Long, words: String = text) = PastNotification("a", "com.a", "T", words, null, at)
        // Posted again with the same text, so it shows with a later time than was kept.
        NotificationStore.putEventForTest(event("a", text, "com.a", ongoing = false))
        assertThat(NotificationHistory.stillShowing(listOf(kept(2)))).containsExactly(kept(2))
        // Only the newest under a key: the first one was dismissed.
        assertThat(NotificationHistory.stillShowing(listOf(kept(2), kept(1)))).containsExactly(kept(2))
        // Something newer came under the key, so the earlier one is no longer there.
        assertThat(NotificationHistory.stillShowing(listOf(kept(2, "other"), kept(1)))).isEmpty()
        NotificationStore.remove("a")
        assertThat(NotificationHistory.stillShowing(listOf(kept(2)))).isEmpty()
    }

    @Test
    fun `leaves out noise, its own, secret ones and codes`() {
        NotificationHistory.start(context)
        post("ongoing", "Playing", ongoing = true)
        post("own", "Allow send_message?", pkg = "io.host")
        post("summary", "3 new messages", flags = Notification.FLAG_GROUP_SUMMARY)
        post("secret", "Private", visibility = Notification.VISIBILITY_SECRET)
        post("code", "Your code is 482913")
        post("kept", "Lunch at 12:30?")
        assertThat(NotificationHistory.list()!!.map { it.key }).containsExactly("kept")
        assertThat(File(dir, "notification-history.jsonl").readText()).doesNotContain("482913")
    }

    @Test
    fun `survives a restart, a damaged line and a line cut short`() {
        val file = File(dir, "h")
        HistoryFile(file, { 1_000 }).apply { add(entry("a", 1, text = "two\nlines \"quoted\"")); add(entry("b", 2, text = null)) }
        file.appendText("\nnot json\n{\"key\":\"c\",\"pack")
        HistoryFile(file, { 1_000 }).add(entry("d", 3))
        assertThat(HistoryFile(file, { 1_000 }).list())
            .containsExactly(entry("d", 3), entry("b", 2, text = null), entry("a", 1, text = "two\nlines \"quoted\"")).inOrder()
    }

    @Test
    fun `the same text posted again is kept once, new text is added`() {
        val history = HistoryFile(File(dir, "h"), { 1_000 })
        history.add(entry("a", 1, text = "one"))
        history.add(entry("a", 2, text = "one"))
        history.add(entry("a", 3, text = "two"))
        assertThat(history.list().map { it.text }).containsExactly("two", "one").inOrder()
    }

    @Test
    fun `the same text after the first was gone is another one`() {
        val history = HistoryFile(File(dir, "h"), { 1_000 })
        history.add(entry("call", 1, text = "Missed call from Mum"))
        history.markGone { it == "call" }
        // A reconnected listener reports the very same one: not new.
        history.add(entry("call", 1, text = "Missed call from Mum"))
        assertThat(history.list()).hasSize(1)
        history.markGone { it == "call" }
        history.add(entry("call", 5, text = "Missed call from Mum"))
        assertThat(history.list().map { it.postedAt }).containsExactly(5L, 1L).inOrder()
        // Still showing, and only posted again.
        history.add(entry("call", 6, text = "Missed call from Mum"))
        assertThat(history.list()).hasSize(2)
    }

    @Test
    fun `a day later it's gone, from the file too`() {
        val file = File(dir, "h")
        var now = 1_000L
        val history = HistoryFile(file, { now })
        history.add(entry("old", 1_000))
        now += NotificationHistory.KEEP_MILLIS
        history.add(entry("new", now))
        assertThat(history.list()).hasSize(2)
        now++
        assertThat(history.list().map { it.key }).containsExactly("new")
        history.deleteExpired()
        assertThat(file.readText()).doesNotContain("old")
        history.add(entry("late", 5))
        assertThat(history.list().map { it.key }).containsExactly("new")
    }

    @Test
    fun `one app can't push out the others, and the file stays bounded`() {
        val file = File(dir, "h")
        val history = HistoryFile(file, { 1_000 }, maxTotal = 20, maxPerApp = 10)
        history.add(entry("mum", 1, pkg = "com.chat"))
        repeat(500) { history.add(entry("spam$it", 2, pkg = "com.spam")) }
        assertThat(history.list().count { it.packageName == "com.spam" }).isEqualTo(10)
        assertThat(history.list().map { it.key }).contains("mum")
        assertThat(history.list().map { it.key }).contains("spam499")
        assertThat(file.readLines().size).isLessThan(80)
        repeat(3) { app -> repeat(9) { history.add(entry("$app-$it", 3, pkg = "com.$app")) } }
        assertThat(history.list()).hasSize(20)
    }

    @Test
    fun `recognises one-time codes`() {
        listOf(
            "Your verification code is 123456",
            "G-482913 is your Google verification code.",
            "123 456 is your WhatsApp code",
            "Use OTP 9921 to pay 40 EUR",
            "Vaš kod za potvrdu: 5521",
            "482913 je vaš kôd za prijavu",
            "Votre mot de passe à usage unique : 482913",
            "Din kode er 123456",
            "Din engångskod är 123456",
            "Codul tău este 123456",
            "Jednokratna lozinka 88213",
            "Ihr Sicherheitscode lautet 4711",
            "mTAN: 129944",
            "Tu código es 8812",
            "Код подтверждения: 4432",
            "您的验证码是 771829",
            "인증번호 [882911]",
            "Login code: G4K9QZ",
        ).forEach { assertThat(it to OneTimeCodes.mayContain(it)).isEqualTo(it to true) }
        listOf(
            "Lunch at 12:30?",
            "Meeting moved to 2026",
            "Your order 99812 has shipped",
            "Tanja sent 1500 photos",
            "Please review my code",
            "Kodiak bears weigh 1500 pounds",
            "Call me on 0912345678",
        ).forEach { assertThat(it to OneTimeCodes.mayContain(it)).isEqualTo(it to false) }
    }
}
