package vn.nghenho

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vn.nghenho.ai.Memory
import vn.nghenho.audio.AdtsAacWriter
import vn.nghenho.audio.AudioConvert
import vn.nghenho.audio.AudioFiles
import vn.nghenho.data.Chunk
import vn.nghenho.data.ConvStatus
import vn.nghenho.data.Conversation
import vn.nghenho.data.SecretBox
import vn.nghenho.data.ActionItem
import vn.nghenho.data.CalEvent
import vn.nghenho.data.EventState
import vn.nghenho.util.Fmt
import vn.nghenho.work.Cleanup
import vn.nghenho.work.Pipeline
import vn.nghenho.work.ProcLog
import vn.nghenho.work.Work
import org.junit.Assert.assertFalse
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Chạy trên thiết bị/máy ảo. Bài pipeline cần máy chủ AI giả lập (chuẩn OpenAI) ở http://10.0.2.2:8766/v1.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun writeTone(file: File, seconds: Int) {
        val w = AdtsAacWriter(file, AudioFiles.SAMPLE_RATE)
        val frame = ShortArray(320)
        var n = 0L
        repeat(seconds * 50) {
            for (i in frame.indices) {
                frame[i] = (8000 * sin(2 * PI * 440 * (n + i) / AudioFiles.SAMPLE_RATE)).toInt().toShort()
            }
            n += frame.size
            w.write(frame, frame.size)
        }
        w.finish()
    }

    private fun durationUs(f: File): Pair<String, Long> {
        val ex = MediaExtractor()
        ex.setDataSource(f.absolutePath)
        val fmt = ex.getTrackFormat(0)
        ex.selectTrack(0)
        var last = 0L
        val buf = java.nio.ByteBuffer.allocate(64 * 1024)
        while (ex.readSampleData(buf, 0) >= 0) { last = ex.sampleTime; ex.advance() }
        ex.release()
        return (fmt.getString(MediaFormat.KEY_MIME) ?: "") to last
    }

    @Test
    fun aacEncoderAndM4aRemux() {
        val aac = File(ctx.cacheDir, "t_tone.aac")
        writeTone(aac, 3)
        assertTrue("aac size=${aac.length()}", aac.length() in 8_000..20_000) // ~32 kbps × 3 s
        val (mime, last) = durationUs(aac)
        assertEquals("audio/mp4a-latm", mime)
        assertTrue("aac last pts=$last", last in 2_700_000..3_100_000)

        val m4a = File(ctx.cacheDir, "t_tone.m4a")
        AudioConvert.adtsToM4a(aac, m4a)
        val head = m4a.readBytes().copyOfRange(4, 8).toString(Charsets.US_ASCII)
        assertEquals("ftyp", head)
        val (mime2, last2) = durationUs(m4a)
        assertEquals("audio/mp4a-latm", mime2)
        assertTrue("m4a last pts=$last2", last2 in 2_700_000..3_100_000)

        // Trình phát của máy đọc được file .aac (nút ▶ trong tab Bản ghi)
        val mp = MediaPlayer()
        mp.setDataSource(aac.absolutePath)
        mp.prepare()
        assertTrue("duration=${mp.duration}", mp.duration in 2_500..3_500)
        mp.release()
    }

    @Test
    fun apiKeysAreEncryptedAtRest() {
        val box = SecretBox()
        val enc = box.encrypt("sk-test-123")!!
        assertTrue(!enc.contains("sk-test"))
        assertEquals("sk-test-123", box.decrypt(enc))
        App.settings.setKey("unit_test", "abc")
        assertEquals("abc", App.settings.key("unit_test"))
        App.settings.setKey("unit_test", "")
        assertEquals("", App.settings.key("unit_test"))
    }

    private fun configureMock() {
        val s = App.settings
        s.sttProvider = "custom"; s.sttModel = "whisper-1"
        s.llmProvider = "custom"; s.llmModel = "mock-llm"
        s.customBaseUrl = "http://10.0.2.2:8766/v1"
        s.language = "vi_en"; s.summaryLang = "vi"; s.userName = "Thanh"; s.keepAudioDays = 7; s.wifiOnly = false
        s.convGapMin = 1; s.latencyMode = 0; s.lastError = ""
    }

    /** Cấu hình máy chủ giả lập cho kịch bản E2E chạy tay (adb … -e class vn.nghenho.DeviceTest#setupE2E). */
    @Test
    fun setupE2E() = configureMock()

    @Test
    fun widgetViewsInflate() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val views = vn.nghenho.service.RecordWidget.buildViews(ctx)
            val v = views.apply(ctx, android.widget.FrameLayout(ctx))
            assertTrue(v != null)
        }
    }

    @Test
    fun fullPipelineWithMockServer() {
        configureMock()

        val dao = App.dao
        val start = System.currentTimeMillis() - 60_000
        val f = File(AudioFiles.dir(ctx), "c_$start.aac")
        writeTone(f, 5)
        val convId = dao.insertConv(Conversation(startedAt = start, endedAt = start + 5_000, status = ConvStatus.CLOSED))
        dao.insertChunk(Chunk(conversationId = convId, path = f.absolutePath, startedAt = start, durationMs = 5_000, speechMs = 4_000))
        Work.kick(ctx, force = true)

        var conv = dao.conv(convId)
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline && conv?.status != ConvStatus.DONE && conv?.status != ConvStatus.FAILED) {
            Thread.sleep(1_000)
            conv = dao.conv(convId)
        }
        val chunks = dao.chunksOf(convId)
        assertEquals("conv=$conv chunks=$chunks", ConvStatus.DONE, conv?.status)
        assertEquals("Họp ngân sách Q4", conv!!.title)
        assertEquals("Công việc", conv.category)
        assertTrue(conv.mindmap.contains("Ngân sách"))
        val segs = dao.segmentsOf(convId)
        assertEquals(2, segs.size)
        assertTrue(segs[0].text.startsWith("Chào anh Minh"))
        assertEquals(start + 2_500, segs[1].startAt)
        // Whisper không tách người nói => AI gán người nói khi tóm tắt
        assertEquals("Bạn", segs[0].speaker)
        assertEquals("Người A", segs[1].speaker)
        assertEquals(1, dao.actionsOf(convId).size)
        val evs = dao.eventsOf(convId)
        assertEquals(1, evs.size)
        assertEquals(evs[0].startAt + 3_600_000L, evs[0].endAt)

        // Hỏi trí nhớ dùng cùng máy chủ giả lập
        val ans = kotlinx.coroutines.runBlocking { Memory.answer("Tuần này tôi hẹn họp gì?") }
        assertTrue(ans, ans.contains("[mock-chat]"))
        assertTrue("Hỏi đáp phải nhận được ký ức của cuộc họp: $ans", ans.contains("context_ok=True"))
    }

    /** Xử lý trực tiếp trong app (không qua WorkManager) + nút "Gửi ngay" bỏ qua thời gian chờ của lỗi 429. */
    @Test
    fun directProcessingAndRetryAfter() {
        configureMock()
        val dao = App.dao
        val start = System.currentTimeMillis() - 30_000
        val f = File(AudioFiles.dir(ctx), "c_$start.aac")
        writeTone(f, 3)
        val convId = dao.insertConv(Conversation(startedAt = start, endedAt = start + 3_000, status = ConvStatus.CLOSED))
        dao.insertChunk(Chunk(conversationId = convId, path = f.absolutePath, startedAt = start, durationMs = 3_000, speechMs = 2_500))
        try {
            // Lần 1: chép lời được nhưng tóm tắt bị 429 "Please try again in 2s"
            mockMode("llm=429&n=1")
            val r1 = processNowWhenFree(userInitiated = true)
            assertTrue("r1=$r1", r1.retry && r1.blockedBy == null)
            assertTrue(Pipeline.lastTransientError.orEmpty(), Pipeline.lastTransientError.orEmpty().contains("Rate limit"))
            assertTrue(Pipeline.notBefore > 0)
            if (System.currentTimeMillis() < Pipeline.notBefore) {
                assertEquals("đang trong thời gian chờ => lượt tự động bỏ qua", null, runBlocking { Pipeline.processNow(ctx) })
            }
            // "Gửi ngay": bỏ qua thời gian chờ
            processNowWhenFree(userInitiated = true)
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline && dao.conv(convId)?.status != ConvStatus.DONE) Thread.sleep(500)
            assertEquals(ConvStatus.DONE, dao.conv(convId)?.status)
            assertEquals(listOf("Bạn", "Người A"), dao.segmentsOf(convId).map { it.speaker })
            val log = ProcLog.recent(80)
            assertTrue(log.joinToString("\n"), log.any { it.contains("Tóm tắt") } && log.any { it.contains("429") || it.contains("Rate limit") })
        } finally {
            mockMode("reset=1")
            Pipeline.deleteConversation(convId, keepOpenActions = false)
        }
    }

    private fun mockMode(q: String) {
        okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8766/mode?$q").build()).execute().close()
    }

    /** processNow trả null khi một lượt khác (WorkManager / lúc mở app) đang chạy: chờ tới lượt. */
    private fun processNowWhenFree(userInitiated: Boolean): Pipeline.DrainResult {
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            runBlocking { Pipeline.processNow(ctx, userInitiated) }?.let { return it }
            if (System.currentTimeMillis() > deadline) error("Pipeline luôn bận")
            Thread.sleep(300)
        }
    }

    @Test
    fun dailyCleanupOnlyOffersFinishedOldConversations() {
        val dao = App.dao
        val s = App.settings
        val now = System.currentTimeMillis()
        val yesterday = Fmt.startOfDay(now) - 6 * 3_600_000L
        s.askCleanupDaily = true; s.cleanupPromptDay = ""; s.cleanupKeptBefore = 0L
        val old = dao.insertConv(Conversation(startedAt = yesterday, endedAt = yesterday + 60_000, status = ConvStatus.DONE, title = "test-old"))
        val openTask = dao.insertAction(ActionItem(conversationId = old, text = "test-việc chưa xong"))
        dao.insertAction(ActionItem(conversationId = old, text = "test-việc đã xong", done = true))
        dao.insertEvents(listOf(CalEvent(conversationId = old, title = "đã thêm", startAt = now + 3_600_000, endAt = now + 7_200_000, state = EventState.ADDED)))
        val waiting = dao.insertConv(Conversation(startedAt = yesterday + 120_000, endedAt = yesterday + 180_000, status = ConvStatus.DONE, title = "test-waiting"))
        dao.insertEvents(listOf(CalEvent(conversationId = waiting, title = "chưa thêm", startAt = now + 86_400_000, endAt = now + 90_000_000)))
        val today = dao.insertConv(Conversation(startedAt = now - 60_000, endedAt = now, status = ConvStatus.DONE, title = "test-today"))
        try {
            assertTrue(Cleanup.shouldAsk(now))
            val plan = Cleanup.dailyPlan(now)
            assertTrue(plan.ids.contains(old))
            assertFalse("còn lịch hẹn chưa thêm vào Lịch => giữ", plan.ids.contains(waiting))
            assertFalse("hôm nay => không hỏi", plan.ids.contains(today))
            assertTrue(plan.waitingCalendar >= 1)
            assertTrue(plan.openTasks >= 1)

            assertEquals(1, Cleanup.delete(listOf(old)))
            Cleanup.snooze(now)
            assertEquals(null, dao.conv(old))
            assertTrue(dao.segmentsOf(old).isEmpty() && dao.eventsOf(old).isEmpty())
            assertEquals("chỉ giữ việc chưa xong", listOf(openTask), dao.actionsOf(old).map { it.id })
            assertFalse("đã trả lời hôm nay => không hỏi lại", Cleanup.shouldAsk(now))
            assertTrue(Cleanup.olderThan(0, now).contains(waiting))
            assertFalse(Cleanup.olderThan(0, now).contains(today))
        } finally {
            listOf(old, waiting, today).forEach { Pipeline.deleteConversation(it, keepOpenActions = false) }
            s.cleanupPromptDay = ""
        }
    }

    /** Lượt 8:00 sáng (CleanupWorker) gọi Cleanup.maybeNotify: thông báo có nút "Xoá N cuộc" / "Giữ lại". */
    @Test
    fun morningCleanupNotification() {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        val now = System.currentTimeMillis()
        val y = Fmt.startOfDay(now) - 4 * 3_600_000L
        val id = App.dao.insertConv(Conversation(startedAt = y, endedAt = y + 60_000, status = ConvStatus.DONE, title = "test-notif"))
        App.settings.askCleanupDaily = true
        App.settings.cleanupPromptDay = ""
        try {
            Cleanup.maybeNotify(ctx)
            Thread.sleep(500)
            val n = nm.activeNotifications.firstOrNull { it.id == vn.nghenho.service.Notifs.CLEANUP_ID }
            assertTrue("chưa thấy thông báo dọn dẹp", n != null)
            val labels = n!!.notification.actions.orEmpty().map { it.title.toString() }
            assertTrue(labels.toString(), labels.any { it.startsWith("Xoá") } && labels.contains("Giữ lại"))
            // Bấm "Giữ lại" ngay trên thông báo
            n.notification.actions.first { it.title.toString() == "Giữ lại" }.actionIntent.send()
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && App.settings.cleanupKeptBefore != Fmt.startOfDay(now)) Thread.sleep(100)
            assertEquals(Fmt.startOfDay(now), App.settings.cleanupKeptBefore)
            assertFalse(Cleanup.shouldAsk())
            Thread.sleep(300)
            assertTrue("bấm xong phải gỡ thông báo", nm.activeNotifications.none { it.id == vn.nghenho.service.Notifs.CLEANUP_ID })
            App.settings.cleanupKeptBefore = 0L
            App.settings.cleanupPromptDay = ""
            // Tắt tuỳ chọn => không hỏi nữa
            App.settings.askCleanupDaily = false
            Cleanup.maybeNotify(ctx)
            Thread.sleep(300)
            assertTrue(nm.activeNotifications.none { it.id == vn.nghenho.service.Notifs.CLEANUP_ID })
        } finally {
            App.settings.askCleanupDaily = true
            Pipeline.deleteConversation(id, keepOpenActions = false)
        }
    }

    /** Flowme: tên hiển thị mới nhưng GIỮ mã gói cũ (cài đè lên NgheNhớ không mất dữ liệu), icon dạng adaptive. */
    @Test
    fun flowmeBrandingKeepsPackageId() {
        val pm = ctx.packageManager
        assertEquals("vn.nghenho", ctx.packageName)
        assertEquals("Flowme", ctx.applicationInfo.loadLabel(pm).toString())
        assertTrue(BuildConfig.VERSION_NAME, BuildConfig.VERSION_NAME.startsWith("2."))
        val icon = pm.getApplicationIcon(ctx.packageName)
        assertTrue("icon=${icon.javaClass}", icon is android.graphics.drawable.AdaptiveIconDrawable)
        val adaptive = icon as android.graphics.drawable.AdaptiveIconDrawable
        assertTrue(adaptive.background != null && adaptive.foreground != null)
        if (android.os.Build.VERSION.SDK_INT >= 33) assertTrue("thiếu lớp monochrome cho icon theo chủ đề", adaptive.monochrome != null)
        // Các drawable thương hiệu dựng được (vector + gradient)
        for (id in listOf(R.drawable.ic_brand_mark, R.drawable.ic_stat_flowme, R.drawable.ic_launcher_background)) {
            assertTrue(androidx.core.content.ContextCompat.getDrawable(ctx, id) != null)
        }
    }

    /** Câu hỏi đang gõ dở được ghi thật xuống đĩa (không chỉ trong bộ nhớ) => thoát/ép dừng app vẫn còn. */
    @Test
    fun chatDraftIsWrittenToDisk() {
        val text = "Mai 9h30 tôi họp với ai? ${System.currentTimeMillis()}"
        App.settings.setDraft("chat", text)
        assertEquals(text, vn.nghenho.data.Settings(ctx).draft("chat"))
        val file = File(ctx.applicationInfo.dataDir, "shared_prefs/nghenho.xml")
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && !(file.exists() && file.readText().contains(text))) Thread.sleep(100)
        assertTrue("bản nháp chưa được ghi xuống ${file.path}", file.readText().contains(text))
        App.settings.setDraft("chat", "")
    }

    /** App bị đóng đúng lúc AI đang trả lời: "Hỏi lại" trả lời câu đã lưu, không lưu trùng câu hỏi. */
    @Test
    fun chatRetryAfterInterruption() {
        configureMock()
        val dao = App.dao
        dao.clearChat()
        dao.insertChat(vn.nghenho.data.ChatMsg(role = "user", text = "Tuần này tôi hẹn họp gì?"))
        val pending = vn.nghenho.util.ChatState.unanswered(dao.lastChat(10).reversed())
        assertTrue(pending != null)
        vn.nghenho.ui.ChatRunner.ask(pending!!.text, saveQuestion = false)
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && dao.lastChat(10).firstOrNull()?.role != "assistant") Thread.sleep(200)
        val msgs = dao.lastChat(10).reversed()
        assertEquals("chỉ 1 câu hỏi + 1 câu trả lời: $msgs", listOf("user", "assistant"), msgs.map { it.role })
        assertTrue(msgs.last().text, msgs.last().text.contains("[mock-chat]"))
        assertEquals(null, vn.nghenho.util.ChatState.unanswered(msgs))
        dao.clearChat()
    }

    // ───────── Bộ nhớ dài hạn (2.1.0) ─────────

    /** Schema Room v1 (Flowme ≤ 2.0.0), chép nguyên văn từ AppDb_Impl trước khi nâng cấp. */
    private val V1_SCHEMA = listOf(
        "CREATE TABLE IF NOT EXISTS `conversations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER NOT NULL, `status` INTEGER NOT NULL, `title` TEXT NOT NULL, `emoji` TEXT NOT NULL, `category` TEXT NOT NULL, `overview` TEXT NOT NULL, `keyPoints` TEXT NOT NULL, `mindmap` TEXT NOT NULL, `trivial` INTEGER NOT NULL, `error` TEXT, `attempts` INTEGER NOT NULL, `notionUrl` TEXT, `processedAt` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_conversations_startedAt` ON `conversations` (`startedAt`)",
        "CREATE INDEX IF NOT EXISTS `index_conversations_status` ON `conversations` (`status`)",
        "CREATE TABLE IF NOT EXISTS `chunks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `path` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `speechMs` INTEGER NOT NULL, `status` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `error` TEXT, `provider` TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_chunks_conversationId` ON `chunks` (`conversationId`)",
        "CREATE INDEX IF NOT EXISTS `index_chunks_status` ON `chunks` (`status`)",
        "CREATE TABLE IF NOT EXISTS `segments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `chunkId` INTEGER NOT NULL, `startAt` INTEGER NOT NULL, `endAt` INTEGER NOT NULL, `speaker` TEXT NOT NULL, `text` TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_segments_conversationId` ON `segments` (`conversationId`)",
        "CREATE INDEX IF NOT EXISTS `index_segments_chunkId` ON `segments` (`chunkId`)",
        "CREATE INDEX IF NOT EXISTS `index_segments_startAt` ON `segments` (`startAt`)",
        "CREATE TABLE IF NOT EXISTS `action_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `text` TEXT NOT NULL, `owner` TEXT NOT NULL, `due` TEXT NOT NULL, `done` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_action_items_conversationId` ON `action_items` (`conversationId`)",
        "CREATE TABLE IF NOT EXISTS `events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `title` TEXT NOT NULL, `startAt` INTEGER NOT NULL, `endAt` INTEGER NOT NULL, `location` TEXT NOT NULL, `notes` TEXT NOT NULL, `state` INTEGER NOT NULL, `calendarEventId` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_events_conversationId` ON `events` (`conversationId`)",
        "CREATE INDEX IF NOT EXISTS `index_events_startAt` ON `events` (`startAt`)",
        "CREATE TABLE IF NOT EXISTS `chat` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `role` TEXT NOT NULL, `text` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)",
    )

    /** Cài đè 2.1.0 lên bản cũ: DB v1 lên v2 giữ nguyên hội thoại + lịch sử hỏi đáp, có thêm bảng bộ nhớ. */
    @Test
    fun migrationFromV1KeepsData() {
        val name = "migrate-test.db"
        ctx.deleteDatabase(name)
        val f = ctx.getDatabasePath(name).also { it.parentFile?.mkdirs() }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            V1_SCHEMA.forEach { db.execSQL(it) }
            db.execSQL(
                "INSERT INTO conversations (startedAt, endedAt, status, title, emoji, category, overview, keyPoints, mindmap, trivial, error, attempts, notionUrl, processedAt) " +
                    "VALUES (1000, 2000, 2, 'Cuộc cũ v1', '💬', 'Khác', 'Tóm tắt cũ', '[]', '', 0, NULL, 0, NULL, 2000)"
            )
            db.execSQL("INSERT INTO chat (role, text, createdAt) VALUES ('user', 'câu hỏi cũ', 1000)")
            db.version = 1
        }
        val adb = vn.nghenho.data.AppDb.create(ctx, name)
        try {
            val d = adb.dao()
            val convs = d.allConvs()
            assertEquals(listOf("Cuộc cũ v1"), convs.map { it.title })
            assertEquals("câu hỏi cũ", d.lastChat(1).single().text)
            val id = d.insertMemory(vn.nghenho.data.MemoryItem(kind = "fact", subject = "Bạn", text = "thử", firstSeen = 1, lastSeen = 1))
            d.insertMemorySource(vn.nghenho.data.MemorySource(id, convs[0].id, 1))
            assertEquals(1, d.sourcesOfMemory(id).size)
            assertEquals(2, adb.openHelper.readableDatabase.version)
        } finally {
            adb.close()
            ctx.deleteDatabase(name)
        }
    }

    private fun processMockConversation(): Long {
        val dao = App.dao
        val start = System.currentTimeMillis() - 20_000
        val f = File(AudioFiles.dir(ctx), "c_$start.aac")
        writeTone(f, 3)
        val convId = dao.insertConv(Conversation(startedAt = start, endedAt = start + 3_000, status = ConvStatus.CLOSED))
        dao.insertChunk(Chunk(conversationId = convId, path = f.absolutePath, startedAt = start, durationMs = 3_000, speechMs = 2_500))
        processNowWhenFree(userInitiated = true)
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline && dao.conv(convId)?.status != ConvStatus.DONE) Thread.sleep(300)
        assertEquals(ConvStatus.DONE, dao.conv(convId)?.status)
        return convId
    }

    /** Học từ hội thoại → cuộc sau cập nhật đúng mục cũ (không trùng) → không lưu mật khẩu → xoá hội thoại vẫn còn trí nhớ. */
    @Test
    fun longTermMemoryLearnsUpdatesAndOutlivesConversations() {
        configureMock()
        mockMode("reset=1")
        val dao = App.dao
        App.settings.memoryEnabled = true
        dao.clearAllMemories()
        var c1 = 0L
        var c2 = 0L
        try {
            c1 = processMockConversation()
            val after1 = dao.allMemories()
            val minh1 = after1.single { it.kind == "person" && it.subject == "anh Minh" }
            assertTrue(after1.any { it.kind == "goal" && it.key == "bao-cao-ngan-sach-q4" })
            assertTrue("không được lưu mật khẩu: $after1", after1.none { it.text.contains("Mật khẩu") })
            assertTrue(dao.sourcesOfMemory(minh1.id).any { it.conversationId == c1 })

            c2 = processMockConversation() // hồ sơ đã có "#id [person] anh Minh" => AI trả "update" đúng id
            val after2 = dao.allMemories()
            val minh2 = after2.single { it.kind == "person" && it.subject == "anh Minh" }
            assertEquals(minh1.id, minh2.id)
            assertTrue(minh2.text, minh2.text.contains("trưởng phòng tài chính"))
            assertTrue(minh2.mentions >= 2)
            assertEquals(1, after2.count { it.key == "bao-cao-ngan-sach-q4" })
            assertTrue(dao.sourcesOfMemory(minh2.id).map { it.conversationId }.containsAll(listOf(c1, c2)))
            assertTrue(ProcLog.recent(80).any { it.contains("Bộ nhớ dài hạn") && it.contains("nhạy cảm") })

            val deleted = c1
            Pipeline.deleteConversation(deleted, keepOpenActions = false)
            c1 = 0
            assertTrue("trí nhớ phải còn sau khi xoá hội thoại", dao.memory(minh2.id) != null)
            assertTrue(dao.sourcesOfMemory(minh2.id).none { it.conversationId == deleted })
            assertTrue(dao.sourcesOfMemory(minh2.id).any { it.conversationId == c2 })
        } finally {
            listOf(c1, c2).filter { it > 0 }.forEach { Pipeline.deleteConversation(it, keepOpenActions = false) }
            dao.clearAllMemories()
        }
    }

    /** Hỏi AI luôn kèm hồ sơ trí nhớ dài hạn; tắt ghi nhớ thì không gửi. */
    @Test
    fun chatUsesLongTermMemoryProfile() {
        configureMock()
        App.settings.memoryEnabled = true
        App.dao.clearAllMemories()
        try {
            assertTrue(runBlocking { vn.nghenho.work.LongMemory.add("person", "chị Lan", "Chị Lan là kế toán trưởng.") })
            assertFalse("thông tin nhạy cảm bị từ chối", runBlocking { vn.nghenho.work.LongMemory.add("fact", "Bạn", "Mã PIN thẻ là 1234") })
            val ans = runBlocking { Memory.answer("Chị Lan là ai?") }
            assertTrue(ans, ans.contains("memory_ok=True"))
            App.settings.memoryEnabled = false
            val off = runBlocking { Memory.answer("Chị Lan là ai?") }
            assertTrue(off, off.contains("memory_ok=False"))
        } finally {
            App.settings.memoryEnabled = true
            App.dao.clearAllMemories()
        }
    }

    /** "Học lại từ hội thoại cũ": đọc tóm tắt các cuộc trước khi có bộ nhớ, ghi nhận nguồn, không học lặp. */
    @Test
    fun backfillLearnsFromOldConversations() {
        configureMock()
        val dao = App.dao
        val s = App.settings
        s.memoryEnabled = true
        dao.clearAllMemories()
        val old = dao.insertConv(
            Conversation(
                startedAt = 5_000, endedAt = 9_000, status = ConvStatus.DONE, title = "Kế hoạch khai trương", overview = "Bàn kế hoạch khai trương khách sạn.",
                processedAt = 9_000,
            )
        )
        s.memorySince = System.currentTimeMillis()
        s.memoryBackfillUpto = 0
        try {
            val r = runBlocking { vn.nghenho.work.LongMemory.backfill() }
            assertEquals(null, r.error)
            assertTrue("$r", r.conversations >= 1 && r.added >= 1)
            val m = dao.allMemories().single { it.key == "khai-truong-khach-san" }
            assertTrue(dao.sourcesOfMemory(m.id).isNotEmpty())
            assertTrue(s.memoryBackfillUpto >= old)
            assertEquals(0, runBlocking { vn.nghenho.work.LongMemory.backfill() }.conversations) // không học lặp
        } finally {
            Pipeline.deleteConversation(old, keepOpenActions = false)
            dao.clearAllMemories()
        }
    }

    /** Dữ liệu mẫu để xem thẻ "Dọn trí nhớ" trên màn hình chính (chạy tay). */
    @Test
    fun setupCleanupDemo() {
        val now = System.currentTimeMillis()
        val y = Fmt.startOfDay(now) - 5 * 3_600_000L
        val id = App.dao.insertConv(
            Conversation(startedAt = y, endedAt = y + 600_000, status = ConvStatus.DONE, title = "Hẹn họp 9h30 sáng mai", emoji = "📅", category = "Công việc", overview = "Bạn hẹn họp lúc 9:30."),
        )
        App.dao.insertEvents(listOf(CalEvent(conversationId = id, title = "Họp", startAt = now + 3_600_000, endAt = now + 7_200_000, state = EventState.ADDED)))
        App.settings.askCleanupDaily = true
        App.settings.cleanupPromptDay = ""
        App.settings.cleanupKeptBefore = 0L
    }
}
