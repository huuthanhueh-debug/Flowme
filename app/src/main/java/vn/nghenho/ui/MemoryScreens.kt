@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package vn.nghenho.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.nghenho.App
import vn.nghenho.ai.Providers
import vn.nghenho.data.Conversation
import vn.nghenho.data.MemoryItem
import vn.nghenho.data.MemoryKind
import vn.nghenho.data.MemorySource
import vn.nghenho.data.MemoryStatus
import vn.nghenho.util.Fmt
import vn.nghenho.work.LongMemory
import kotlin.math.ceil

/** Chế độ xem của tab Trí nhớ (giữ ở đây để màn hình chính có thể mở thẳng Hồ sơ / Mục tiêu). */
object MemoryNav {
    const val CONVERSATIONS = 0
    const val PROFILE = 1
    const val GOALS = 2
    val view = MutableStateFlow(CONVERSATIONS)
}

// ───────────────────────── Hồ sơ trí nhớ ("memory files") ─────────────────────────

@Composable
fun ProfileView(onOpenConv: (Long) -> Unit) {
    val items by remember { App.dao.memoriesFlow() }.collectAsStateWithLifecycle(emptyList())
    val sources by remember { App.dao.memorySourcesFlow() }.collectAsStateWithLifecycle(emptyList())
    val ver by App.settings.changes.collectAsStateWithLifecycle()
    val enabled = remember(ver) { App.settings.memoryEnabled }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<MemoryItem?>(null) }
    var adding by remember { mutableStateOf(false) }
    var showOld by rememberSaveable { mutableStateOf(false) }
    val bySrc = remember(sources) { sources.groupBy { it.memoryId } }
    val q = query.trim()
    val visible = remember(items, q) {
        items.filter { it.kind != MemoryKind.GOAL && (q.isEmpty() || it.text.contains(q, true) || it.subject.contains(q, true)) }
    }
    val active = visible.filter { it.status == MemoryStatus.ACTIVE }
    val aboutYou = active.filter { it.kind == MemoryKind.FACT }
    val people = active.filter { it.kind == MemoryKind.PERSON }.groupBy { it.subject.ifBlank { "Không rõ tên" } }.toSortedMap()
    val dates = active.filter { it.kind == MemoryKind.DATE }
    val old = visible.filter { it.status != MemoryStatus.ACTIVE }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (!enabled) item { InfoCard("⚠️ Ghi nhớ dài hạn đang tắt. Bật lại trong Cài đặt → Bộ nhớ dài hạn.") }
        item { BackfillCard() }
        item {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${active.size} điều · ${people.size} người · ${dates.size} ngày quan trọng",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { adding = true }) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Thêm")
                }
            }
        }
        item {
            OutlinedTextField(
                query, { query = it }, placeholder = { Text("Tìm trong hồ sơ…") }, leadingIcon = { Icon(Icons.Filled.Search, null) },
                singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        if (active.isEmpty() && old.isEmpty()) {
            item {
                EmptyHint(
                    if (q.isNotEmpty()) "Không có điều nào khớp." else
                        "Flowme chưa ghi nhớ điều gì. Sau mỗi cuộc hội thoại có nội dung, AI sẽ rút ra điều đáng nhớ lâu dài về bạn, người quen, ngày quan trọng và mục tiêu – bạn xem, sửa, ghim hoặc xoá được ở đây.",
                    Modifier.fillMaxWidth(),
                )
            }
        }
        if (aboutYou.isNotEmpty()) {
            item { SectionTitle("Về bạn") }
            items(aboutYou, key = { "f${it.id}" }) { m -> MemoryRow(m, bySrc[m.id].orEmpty(), onOpenConv, onEdit = { editing = m }) }
        }
        if (people.isNotEmpty()) {
            item { SectionTitle("Người quen") }
            people.forEach { (name, list) ->
                item(key = "p_$name") { PersonCard(name, list, bySrc, onOpenConv) { editing = it } }
            }
        }
        if (dates.isNotEmpty()) {
            item { SectionTitle("Ngày quan trọng") }
            items(dates, key = { "d${it.id}" }) { m -> MemoryRow(m, bySrc[m.id].orEmpty(), onOpenConv, onEdit = { editing = m }) }
        }
        if (old.isNotEmpty()) {
            item {
                TextButton(onClick = { showOld = !showOld }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(if (showOld) "Ẩn điều đã cũ" else "Điều đã cũ (${old.size})")
                }
            }
            if (showOld) items(old, key = { "o${it.id}" }) { m -> MemoryRow(m, bySrc[m.id].orEmpty(), onOpenConv, onEdit = { editing = m }) }
        }
    }

    if (adding) MemoryEditDialog(null, MemoryKind.FACT, onDismiss = { adding = false })
    editing?.let { m -> MemoryEditDialog(m, m.kind, onDismiss = { editing = null }) }
}

@Composable
private fun PersonCard(
    name: String, list: List<MemoryItem>, bySrc: Map<Long, List<MemorySource>>, onOpenConv: (Long) -> Unit, onEdit: (MemoryItem) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLowest),
        border = BorderStroke(1.dp, cs.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Column(Modifier.padding(vertical = 6.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, color = speakerColor(name), modifier = Modifier.padding(start = 16.dp, top = 6.dp))
            list.forEach { m -> MemoryRow(m, bySrc[m.id].orEmpty(), onOpenConv, onEdit = { onEdit(m) }, inCard = true) }
        }
    }
}

@Composable
private fun MemoryRow(
    m: MemoryItem, sources: List<MemorySource>, onOpenConv: (Long) -> Unit, onEdit: () -> Unit, inCard: Boolean = false,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    val inactive = m.status != MemoryStatus.ACTIVE
    val body: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).alpha(if (inactive) 0.6f else 1f)) {
                Text(m.text, style = MaterialTheme.typography.bodyMedium)
                Text(
                    buildString {
                        if (m.pinned) append("★ Ghim · ")
                        if (m.manual) append("Bạn tự ghi · ")
                        append(if (m.mentions > 1) "nhắc ${m.mentions} lần · " else "")
                        append("cập nhật ${Fmt.dm(m.lastSeen)}")
                        if (m.status == MemoryStatus.RETIRED) append(" · đã cũ")
                    },
                    style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Tuỳ chọn", tint = cs.onSurfaceVariant) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (m.pinned) "Bỏ ghim" else "Ghim (luôn nhớ)") }, leadingIcon = { Icon(Icons.Filled.Star, null) },
                        onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setPinned(m, !m.pinned) } },
                    )
                    DropdownMenuItem(text = { Text("Sửa") }, onClick = { menu = false; onEdit() })
                    val src = sources.firstOrNull()
                    if (src != null) DropdownMenuItem(text = { Text("Xem cuộc hội thoại nguồn") }, onClick = { menu = false; onOpenConv(src.conversationId) })
                    if (inactive) {
                        DropdownMenuItem(text = { Text("Khôi phục") }, onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setStatus(m, MemoryStatus.ACTIVE) } })
                    } else if (m.kind != MemoryKind.GOAL) {
                        DropdownMenuItem(text = { Text("Đánh dấu đã cũ") }, onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setStatus(m, MemoryStatus.RETIRED) } })
                    }
                    DropdownMenuItem(
                        text = { Text("Quên điều này", color = cs.error) },
                        onClick = {
                            menu = false
                            scope.launch { withContext(Dispatchers.IO) { LongMemory.forget(m) }; toast(ctx, "Flowme đã quên điều này") }
                        },
                    )
                }
            }
        }
    }
    if (inCard) body() else Card(
        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLowest),
        border = BorderStroke(1.dp, if (m.pinned) cs.primary.copy(alpha = 0.4f) else cs.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) { body() }
}

// ───────────────────────── Mục tiêu ("Goals") ─────────────────────────

@Composable
fun GoalsView(onOpenConv: (Long) -> Unit) {
    val items by remember { App.dao.memoriesFlow() }.collectAsStateWithLifecycle(emptyList())
    val sources by remember { App.dao.memorySourcesFlow() }.collectAsStateWithLifecycle(emptyList())
    val convs by remember { App.dao.convsFlow() }.collectAsStateWithLifecycle(emptyList())
    val convById = remember(convs) { convs.associateBy { it.id } }
    val bySrc = remember(sources) { sources.groupBy { it.memoryId } }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<MemoryItem?>(null) }
    var showDone by rememberSaveable { mutableStateOf(false) }
    val goals = items.filter { it.kind == MemoryKind.GOAL }
    val active = goals.filter { it.status == MemoryStatus.ACTIVE }.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.importance }.thenByDescending { it.lastSeen })
    val done = goals.filter { it.status != MemoryStatus.ACTIVE }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${active.size} mục tiêu đang theo đuổi · ${done.count { it.status == MemoryStatus.DONE }} đã xong",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { adding = true }) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Mục tiêu mới")
                }
            }
        }
        if (active.isEmpty()) {
            item {
                EmptyHint(
                    "Chưa có mục tiêu nào. Khi bạn nói về một dự án hay mục tiêu dài hạn (khai trương, giảm cân, học tiếng Anh…), Flowme tự theo dõi tiến độ qua từng cuộc hội thoại.",
                    Modifier.fillMaxWidth(),
                )
            }
        }
        items(active, key = { "g${it.id}" }) { g -> GoalCard(g, bySrc[g.id].orEmpty(), convById, onOpenConv) { editing = g } }
        if (done.isNotEmpty()) {
            item {
                TextButton(onClick = { showDone = !showDone }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(if (showDone) "Ẩn mục tiêu đã xong" else "Đã xong / đã bỏ (${done.size})")
                }
            }
            if (showDone) items(done, key = { "gd${it.id}" }) { g -> GoalCard(g, bySrc[g.id].orEmpty(), convById, onOpenConv) { editing = g } }
        }
    }
    if (adding) MemoryEditDialog(null, MemoryKind.GOAL, onDismiss = { adding = false })
    editing?.let { m -> MemoryEditDialog(m, m.kind, onDismiss = { editing = null }) }
}

@Composable
private fun GoalCard(
    g: MemoryItem, sources: List<MemorySource>, convById: Map<Long, Conversation>, onOpenConv: (Long) -> Unit, onEdit: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val fx = LocalFlowme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    val isDone = g.status == MemoryStatus.DONE
    val trail = sources.mapNotNull { s -> convById[s.conversationId]?.let { s to it } }.take(5)
    Card(
        colors = CardDefaults.cardColors(containerColor = if (isDone) cs.surfaceContainerLow else cs.surfaceContainerLowest),
        border = BorderStroke(1.dp, if (isDone) fx.success.copy(alpha = 0.4f) else cs.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isDone) Icon(Icons.Filled.CheckCircle, null, tint = fx.success, modifier = Modifier.size(20.dp).padding(end = 6.dp))
                Text(
                    g.subject.ifBlank { "Mục tiêu" }, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Tuỳ chọn", tint = cs.onSurfaceVariant) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(if (g.pinned) "Bỏ ghim" else "Ghim") }, onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setPinned(g, !g.pinned) } })
                        DropdownMenuItem(text = { Text("Sửa") }, onClick = { menu = false; onEdit() })
                        if (g.status != MemoryStatus.ACTIVE) {
                            DropdownMenuItem(text = { Text("Mở lại") }, onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setStatus(g, MemoryStatus.ACTIVE) } })
                        } else {
                            DropdownMenuItem(text = { Text("Bỏ mục tiêu") }, onClick = { menu = false; scope.launch(Dispatchers.IO) { LongMemory.setStatus(g, MemoryStatus.RETIRED) } })
                        }
                        DropdownMenuItem(
                            text = { Text("Quên mục tiêu này", color = cs.error) },
                            onClick = { menu = false; scope.launch { withContext(Dispatchers.IO) { LongMemory.forget(g) }; toast(ctx, "Đã xoá mục tiêu") } },
                        )
                    }
                }
            }
            Text(g.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 12.dp))
            Text(
                "Bắt đầu ${Fmt.dm(g.firstSeen)} · cập nhật ${Fmt.dm(g.lastSeen)}" + if (g.mentions > 1) " · nhắc ${g.mentions} lần" else "",
                style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
            )
            if (trail.isNotEmpty()) {
                Text("DÒNG THỜI GIAN", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                trail.forEach { (s, c) ->
                    Text(
                        "${Fmt.dm(s.at)}  ${c.emoji} ${c.title.ifBlank { "Cuộc trò chuyện" }}",
                        style = MaterialTheme.typography.bodySmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clickable { onOpenConv(c.id) }.padding(vertical = 4.dp),
                    )
                }
            }
            if (g.status == MemoryStatus.ACTIVE) {
                FilledTonalButton(
                    onClick = { scope.launch { withContext(Dispatchers.IO) { LongMemory.setStatus(g, MemoryStatus.DONE) }; toast(ctx, "Chúc mừng! Mục tiêu đã hoàn thành") } },
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text("Đã xong") }
            }
        }
    }
}

// ───────────────────────── Thêm / sửa ─────────────────────────

@Composable
fun MemoryEditDialog(initial: MemoryItem?, defaultKind: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(initial?.kind ?: defaultKind) }
    var subject by remember { mutableStateOf(initial?.subject ?: if (defaultKind == MemoryKind.FACT) "Bạn" else "") }
    var text by remember { mutableStateOf(initial?.text ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Thêm điều cần nhớ" else "Sửa điều đã nhớ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryKind.ALL.forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(LongMemory.label(k)) }) }
                }
                OutlinedTextField(
                    subject, { subject = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(when (kind) { MemoryKind.PERSON -> "Tên người"; MemoryKind.GOAL -> "Tên mục tiêu / dự án"; else -> "Chủ thể" }) },
                )
                OutlinedTextField(text, { text = it }, label = { Text("Nội dung") }, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                Text(
                    "Flowme không lưu mật khẩu, mã OTP, số thẻ, số tài khoản hay số giấy tờ.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        if (initial == null) LongMemory.add(kind, subject, text) else LongMemory.edit(initial, kind, subject, text)
                    }
                    if (ok) onDismiss() else toast(ctx, "Nội dung có thông tin nhạy cảm (mật khẩu, số thẻ, số tài khoản…) – Flowme không lưu.")
                }
            }) { Text("Lưu") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Huỷ") } },
    )
}

// ───────────────────────── Học lại & thẻ màn hình chính ─────────────────────────

@Composable
fun BackfillCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ver by App.settings.changes.collectAsStateWithLifecycle()
    val s = App.settings
    val count by remember(ver) { App.dao.backfillCountFlow(s.memorySince, s.memoryBackfillUpto) }.collectAsStateWithLifecycle(0)
    val running by LongMemory.backfillRunning.collectAsStateWithLifecycle()
    val ready = remember(ver) { s.memoryEnabled && Providers.llmReady(s) }
    if (count == 0 || !ready) return
    val calls = ceil(count / 12.0).toInt()
    InfoCard(
        "Có $count cuộc hội thoại từ trước khi có bộ nhớ dài hạn. Flowme có thể đọc lại tóm tắt của chúng để học (khoảng $calls lượt gọi AI).",
        if (running) "Đang học…" else "Học lại",
    ) {
        if (running) return@InfoCard
        scope.launch {
            val r = App.instance.io.async { LongMemory.backfill() }.await()
            toast(ctx, r.error?.let { "Học lại dừng: $it" } ?: "Đã học ${r.conversations} cuộc: +${r.added} điều mới, ${r.updated} cập nhật")
        }
    }
}

/** Thẻ "Bộ nhớ dài hạn" trên màn hình chính. */
@Composable
fun MemoryHomeCard(weekStart: Long, onOpen: (Int) -> Unit) {
    val ver by App.settings.changes.collectAsStateWithLifecycle()
    if (!remember(ver) { App.settings.memoryEnabled }) return
    val total by remember { App.dao.activeMemoryCountFlow() }.collectAsStateWithLifecycle(0)
    val goals by remember { App.dao.activeGoalCountFlow() }.collectAsStateWithLifecycle(0)
    val week by remember(weekStart) { App.dao.memoriesSinceFlow(weekStart) }.collectAsStateWithLifecycle(0)
    val cs = MaterialTheme.colorScheme
    Card(
        onClick = { onOpen(MemoryNav.PROFILE) },
        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLowest),
        border = BorderStroke(1.dp, cs.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            BrandMark(36.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Bộ nhớ dài hạn", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (total == 0) "Flowme sẽ tự học điều đáng nhớ sau mỗi cuộc hội thoại"
                    else "$total điều đã nhớ · $goals mục tiêu" + if (week > 0) " · +$week tuần này" else "",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                )
            }
            if (goals > 0) TextButton(onClick = { onOpen(MemoryNav.GOALS) }) { Text("Mục tiêu") }
        }
    }
}
