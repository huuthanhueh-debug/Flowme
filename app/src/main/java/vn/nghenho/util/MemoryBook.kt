package vn.nghenho.util

import vn.nghenho.data.MemoryItem
import vn.nghenho.data.MemoryKind
import vn.nghenho.data.MemoryStatus
import java.text.Normalizer

/** Một thay đổi bộ nhớ dài hạn do AI đề xuất (trích từ "memory_updates"). */
data class MemoryOp(
    val op: String,
    val id: Long = 0,
    val kind: String = MemoryKind.FACT,
    val subject: String = "",
    val text: String = "",
    val key: String = "",
    val importance: Int = 2,
    /** Cuộc hội thoại nguồn (khi học lại nhiều cuộc một lượt); 0 = cuộc đang tóm tắt. */
    val conv: Long = 0,
)

/**
 * Bộ nhớ dài hạn kiểu "Active Memory": gộp các đề xuất của AI vào những điều đã nhớ
 * (thêm / cập nhật / hoàn thành mục tiêu / bỏ điều đã cũ), lọc thông tin nhạy cảm,
 * và chọn những điều quan trọng nhất đưa vào ngữ cảnh AI. Thuần Kotlin – có unit test.
 */
object MemoryBook {
    /** Tối đa số thay đổi áp dụng từ một cuộc hội thoại (tránh AI "ghi tràn"). */
    const val MAX_OPS = 8
    const val MAX_TEXT = 240

    data class Plan(
        /** Mục mới + id cuộc hội thoại nguồn. */
        val inserts: List<Pair<MemoryItem, Long>>,
        /** Mục đã có được cập nhật + id cuộc hội thoại nguồn. */
        val updates: List<Pair<MemoryItem, Long>>,
        val skippedSensitive: Int,
    ) {
        val isEmpty get() = inserts.isEmpty() && updates.isEmpty()
    }

    /** "Anh Minh – vai trò" → "anh-minh-vai-tro" */
    fun normKey(s: String): String {
        val noMarks = Normalizer.normalize(s.lowercase().replace('đ', 'd'), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return noMarks.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60)
    }

    private fun normText(s: String) = normKey(s)

    private val SENSITIVE = Regex(
        "(?i)(mật\\s*khẩu|password|passcode|mã\\s*pin|\\bpin\\b|\\botp\\b|mã\\s*xác\\s*(thực|nhận)|số\\s*thẻ|\\bcvv\\b|" +
            "số\\s*tài\\s*khoản|stk\\b|cccd|cmnd|căn\\s*cước|hộ\\s*chiếu|passport|api\\s*key)"
    )
    private val DIGIT_RUN = Regex("\\d[\\d .\\-]{7,}\\d")

    /** Không bao giờ ghi nhớ mật khẩu, mã OTP, số thẻ/tài khoản, giấy tờ tuỳ thân, chuỗi số dài (≥ 9 chữ số). */
    fun isSensitive(text: String): Boolean =
        SENSITIVE.containsMatchIn(text) || DIGIT_RUN.findAll(text).any { m -> m.value.count(Char::isDigit) >= 9 }

    /**
     * Gộp các thay đổi AI đề xuất vào bộ nhớ hiện có.
     * - "add"/"update": tìm mục trùng (theo id → theo loại+khoá → theo nội dung); có thì cập nhật, chưa có thì thêm.
     * - "complete": đánh dấu mục tiêu đã xong. "retire": đánh dấu đã cũ (mục đã ghim thì giữ nguyên).
     * - Id không tồn tại: "update" coi như thêm mới; "complete"/"retire" bỏ qua.
     */
    fun plan(existing: List<MemoryItem>, ops: List<MemoryOp>, sourceConv: Long, now: Long): Plan {
        // id > 0: mục đã có; id < 0: mục mới tạm thời trong lượt này
        val work = LinkedHashMap<Long, MemoryItem>()
        existing.forEach { work[it.id] = it }
        val changed = LinkedHashSet<Long>()
        val source = HashMap<Long, Long>()
        var nextTemp = -1L
        var applied = 0
        var sensitive = 0

        fun findMatch(kind: String, key: String, text: String): MemoryItem? {
            val nt = normText(text)
            val candidates = work.values.filter { m ->
                (key.isNotEmpty() && m.key == key && m.kind == kind) || (nt.isNotEmpty() && normText(m.text) == nt)
            }
            return candidates.minByOrNull { if (it.status == MemoryStatus.ACTIVE) 0 else 1 }
        }

        for (raw in ops) {
            if (applied >= MAX_OPS) break
            val op = raw.op.trim().lowercase()
            if (op !in setOf("add", "update", "complete", "retire")) continue
            val kind = raw.kind.trim().lowercase().let { if (it in MemoryKind.ALL) it else MemoryKind.FACT }
            val text = raw.text.trim().replace(Regex("\\s+"), " ").take(MAX_TEXT)
            val subject = raw.subject.trim().replace(Regex("\\s+"), " ").take(60)
            if (text.isNotEmpty() && isSensitive("$subject $text")) { sensitive++; continue }
            val key = normKey(raw.key.ifBlank { "$subject ${text.split(' ').take(6).joinToString(" ")}" })
            val importance = raw.importance.coerceIn(1, 3)
            val src = if (raw.conv > 0) raw.conv else sourceConv
            val target = (if (raw.id != 0L) work[raw.id] else null) ?: findMatch(kind, key, text)

            val result: MemoryItem = when (op) {
                "add", "update" -> {
                    if (text.isEmpty()) continue
                    target?.copy(
                        text = text,
                        subject = subject.ifBlank { target.subject },
                        kind = if (op == "update") kind else target.kind,
                        key = target.key.ifBlank { key },
                        importance = importance,
                        status = MemoryStatus.ACTIVE,
                        mentions = target.mentions + 1,
                        lastSeen = now,
                        updatedAt = now,
                    ) ?: MemoryItem(
                        id = nextTemp--, kind = kind, subject = subject, text = text, key = key, importance = importance,
                        firstSeen = now, lastSeen = now, updatedAt = now,
                    )
                }
                "complete" -> target?.copy(
                    status = MemoryStatus.DONE,
                    text = text.ifBlank { target.text },
                    mentions = target.mentions + 1,
                    lastSeen = now,
                    updatedAt = now,
                ) ?: continue
                else -> { // retire
                    if (target == null || target.pinned) continue
                    target.copy(status = MemoryStatus.RETIRED, updatedAt = now)
                }
            }
            work[result.id] = result
            changed += result.id
            source[result.id] = src
            applied++
        }

        val inserts = changed.filter { it < 0 }.map { work.getValue(it).copy(id = 0) to (source[it] ?: 0L) }
        val updates = changed.filter { it > 0 }.map { work.getValue(it) to (source[it] ?: 0L) }
        return Plan(inserts, updates, sensitive)
    }

    /** Điểm ưu tiên khi chọn đưa vào ngữ cảnh AI: ghim > quan trọng > hay được nhắc > mới gần đây. */
    fun score(m: MemoryItem, now: Long): Int {
        val days = ((now - m.lastSeen) / 86_400_000L).toInt().coerceAtLeast(0)
        return (if (m.pinned) 1000 else 0) + m.importance * 30 + m.mentions.coerceAtMost(10) * 5 + (60 - days).coerceAtLeast(0)
    }

    /**
     * Hồ sơ trí nhớ dạng văn bản cho prompt: mỗi dòng "#id [loại] chủ thể: nội dung".
     * Gồm mục đang hiệu lực + mục tiêu vừa hoàn thành trong 30 ngày; giới hạn số dòng và số ký tự.
     */
    fun profileForPrompt(items: List<MemoryItem>, now: Long, maxItems: Int = 60, maxChars: Int = 6_000): String {
        val recentDone = now - 30L * 86_400_000L
        val picked = items
            .filter { it.status == MemoryStatus.ACTIVE || (it.status == MemoryStatus.DONE && it.kind == MemoryKind.GOAL && it.updatedAt >= recentDone) }
            .sortedByDescending { score(it, now) }
            .take(maxItems)
            .sortedWith(compareBy<MemoryItem> { MemoryKind.ALL.indexOf(it.kind) }.thenBy { it.subject.lowercase() }.thenBy { it.id })
        val sb = StringBuilder()
        for (m in picked) {
            val line = "#${m.id} [${m.kind}] ${m.subject.ifBlank { "Bạn" }}: ${m.text}" +
                (if (m.status == MemoryStatus.DONE) " [đã xong]" else "") + (if (m.pinned) " [ghim]" else "")
            if (sb.length + line.length + 1 > maxChars) break
            sb.appendLine(line)
        }
        return sb.toString().trimEnd()
    }
}
