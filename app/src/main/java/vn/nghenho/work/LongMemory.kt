package vn.nghenho.work

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import vn.nghenho.App
import vn.nghenho.ai.Llm
import vn.nghenho.ai.Parse
import vn.nghenho.ai.Prompts
import vn.nghenho.data.MemoryItem
import vn.nghenho.data.MemoryKind
import vn.nghenho.data.MemoryStatus
import vn.nghenho.util.Keywords
import vn.nghenho.util.MemoryBook
import vn.nghenho.util.MemoryOp

/**
 * Bộ nhớ dài hạn kiểu "Active Memory" của Meta Muse – chạy hoàn toàn trên máy:
 * sau mỗi cuộc hội thoại AI đề xuất điều đáng nhớ, Flowme gộp vào hồ sơ (về bạn, người quen,
 * ngày quan trọng, mục tiêu). Hồ sơ đi kèm mỗi lần tóm tắt và Hỏi AI, nên Flowme "nhớ" qua nhiều tuần, tháng
 * – kể cả khi cuộc hội thoại gốc đã bị xoá.
 */
object LongMemory {
    private val lock = Mutex()
    val backfillRunning = MutableStateFlow(false)

    data class BackfillResult(val conversations: Int, val added: Int, val updated: Int, val error: String? = null)

    fun enabled() = App.settings.memoryEnabled

    /** Hồ sơ cho prompt; null nếu người dùng đã tắt ghi nhớ dài hạn. */
    fun profileOrNull(now: Long = System.currentTimeMillis()): String? =
        if (!enabled()) null else MemoryBook.profileForPrompt(App.dao.allMemories(), now)

    /** Hồ sơ cho Hỏi AI: phần quan trọng nhất + những điều khớp từ khoá câu hỏi. */
    fun profileFor(question: String, now: Long = System.currentTimeMillis()): String {
        if (!enabled()) return ""
        val dao = App.dao
        val all = dao.allMemories()
        val hits = Keywords.extract(question).flatMap { dao.searchMemories("%$it%", 20) }.map { it.id }.toSet()
        val boosted = all.map { if (it.id in hits) it.copy(importance = 3, mentions = it.mentions + 5) else it }
        return MemoryBook.profileForPrompt(boosted, now, maxItems = 80, maxChars = 8_000)
    }

    /** Gộp đề xuất của AI sau khi tóm tắt một cuộc hội thoại. Trả về số mục thay đổi. */
    suspend fun learn(convId: Long, ops: List<MemoryOp>, now: Long = System.currentTimeMillis()): Int {
        if (!enabled() || ops.isEmpty()) return 0
        return lock.withLock {
            val dao = App.dao
            val plan = MemoryBook.plan(dao.allMemories(), ops, convId, now)
            if (!plan.isEmpty) dao.saveMemories(plan.inserts, plan.updates, now)
            if (!plan.isEmpty || plan.skippedSensitive > 0) {
                ProcLog.add(
                    "🧠 Bộ nhớ dài hạn: +${plan.inserts.size} mới, ${plan.updates.size} cập nhật" +
                        if (plan.skippedSensitive > 0) " (bỏ ${plan.skippedSensitive} thông tin nhạy cảm)" else ""
                )
            }
            plan.inserts.size + plan.updates.size
        }
    }

    /**
     * "Học lại từ hội thoại cũ": đọc TÓM TẮT (không đọc lại bản ghi) các cuộc đã xử lý trước khi có bộ nhớ dài hạn,
     * mỗi lượt gọi AI ~12 cuộc. Dừng giữa chừng vẫn giữ tiến độ (memoryBackfillUpto).
     */
    suspend fun backfill(batchSize: Int = 12, maxBatches: Int = 30): BackfillResult {
        if (!enabled()) return BackfillResult(0, 0, 0, "Ghi nhớ dài hạn đang tắt")
        if (!backfillRunning.compareAndSet(false, true)) return BackfillResult(0, 0, 0, "Đang học lại – chờ một chút")
        var convs = 0
        var added = 0
        var updated = 0
        try {
            val s = App.settings
            val dao = App.dao
            repeat(maxBatches) {
                val batch = dao.backfillCandidates(s.memorySince, s.memoryBackfillUpto, batchSize)
                if (batch.isEmpty()) return BackfillResult(convs, added, updated)
                val raw = Llm.complete(
                    Prompts.backfillSystem(s.summaryLang),
                    Prompts.backfillUser(batch, MemoryBook.profileForPrompt(dao.allMemories(), System.currentTimeMillis())),
                    Prompts.MEMORY_SCHEMA,
                )
                val ids = batch.map { it.id }.toSet()
                // Nguồn phải là một cuộc trong lượt này; sai mã thì không gắn nguồn
                val ops = Parse.memoryOps(raw).map { if (it.conv in ids) it else it.copy(conv = 0) }
                val now = System.currentTimeMillis()
                lock.withLock {
                    val plan = MemoryBook.plan(dao.allMemories(), ops, 0, now)
                    if (!plan.isEmpty) dao.saveMemories(plan.inserts, plan.updates, now)
                    added += plan.inserts.size
                    updated += plan.updates.size
                }
                convs += batch.size
                s.memoryBackfillUpto = batch.last().id
            }
            return BackfillResult(convs, added, updated)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return BackfillResult(convs, added, updated, e.message ?: e.javaClass.simpleName)
        } finally {
            if (convs > 0) ProcLog.add("🧠 Học lại $convs cuộc cũ: +$added mới, $updated cập nhật")
            backfillRunning.value = false
        }
    }

    // ── Thao tác của người dùng (xem/sửa như "memory files" của Muse) ──

    suspend fun add(kind: String, subject: String, text: String, now: Long = System.currentTimeMillis()): Boolean {
        val t = text.trim()
        if (t.isEmpty() || MemoryBook.isSensitive("$subject $t")) return false
        lock.withLock {
            App.dao.insertMemory(
                MemoryItem(
                    kind = if (kind in MemoryKind.ALL) kind else MemoryKind.FACT, subject = subject.trim().take(60),
                    text = t.take(MemoryBook.MAX_TEXT), key = MemoryBook.normKey("$subject $t"), importance = 3,
                    manual = true, firstSeen = now, lastSeen = now, updatedAt = now,
                )
            )
        }
        return true
    }

    suspend fun edit(m: MemoryItem, kind: String, subject: String, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || MemoryBook.isSensitive("$subject $t")) return false
        lock.withLock {
            App.dao.updateMemory(
                m.copy(
                    kind = if (kind in MemoryKind.ALL) kind else m.kind, subject = subject.trim().take(60),
                    text = t.take(MemoryBook.MAX_TEXT), manual = true, updatedAt = System.currentTimeMillis(),
                )
            )
        }
        return true
    }

    suspend fun setPinned(m: MemoryItem, pinned: Boolean) = lock.withLock { App.dao.updateMemory(m.copy(pinned = pinned)) }

    suspend fun setStatus(m: MemoryItem, status: Int) = lock.withLock {
        App.dao.updateMemory(m.copy(status = status, updatedAt = System.currentTimeMillis()))
    }

    suspend fun forget(m: MemoryItem) = lock.withLock { App.dao.forgetMemory(m.id) }

    suspend fun clearAll() = lock.withLock {
        App.dao.clearAllMemories()
        ProcLog.add("🧠 Đã xoá toàn bộ hồ sơ trí nhớ")
    }

    fun label(kind: String): String = when (kind) {
        MemoryKind.PERSON -> "Người quen"
        MemoryKind.DATE -> "Ngày quan trọng"
        MemoryKind.GOAL -> "Mục tiêu"
        else -> "Về bạn"
    }

    fun isGoalDone(m: MemoryItem) = m.kind == MemoryKind.GOAL && m.status == MemoryStatus.DONE
}
