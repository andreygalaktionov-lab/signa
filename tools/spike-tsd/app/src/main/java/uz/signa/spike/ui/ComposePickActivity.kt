package uz.signa.spike.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uz.signa.spike.R
import uz.signa.spike.scan.Gs
import uz.signa.spike.metrics.Metrics

/** Экран отбора на Jetpack Compose (LazyColumn). */
class ComposePickActivity : PickActivityBase() {
    override val uiName = Metrics.UI_COMPOSE

    private var uiState by mutableStateOf(PickState.EMPTY)
    private var burstText by mutableStateOf<String?>(null)
    private var burstRunning by mutableStateOf(false)
    private val listState = LazyListState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                PickScreen(
                    state = uiState,
                    burstText = burstText,
                    burstRunning = burstRunning,
                    listState = listState,
                    onBurst = { toggleBurst(); burstRunning = burstIndex >= 0 },
                    onHeaderDrawn = ::onFrameDrawn,
                )
            }
        }
    }

    override fun render(state: PickState, change: Change?) {
        uiState = state
        val line = state.last?.line
        if (change != null && line != null && !line.done) {
            // Строка скана должна быть видна; прокрутка применяется в том же кадре, что и новое состояние.
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == change.newIndex }
            val fully = item != null && item.offset >= info.viewportStartOffset && item.offset + item.size <= info.viewportEndOffset
            if (!fully) listState.requestScrollToItem(change.newIndex)
        }
    }

    override fun renderBurst(text: String?) {
        burstText = text
        burstRunning = burstIndex >= 0
    }
}

private val OkBg = Color(0xFFE8F5E9)
private val OkFg = Color(0xFF1B5E20)
private val ErrBg = Color(0xFFFFEBEE)
private val ErrFg = Color(0xFFB71C1C)
private val WarnBg = Color(0xFFFFF3E0)
private val WarnFg = Color(0xFFE65100)
private val DoneBg = Color(0xFFC8E6C9)
private val SubFg = Color(0xFF424242)

@Composable
private fun PickScreen(
    state: PickState,
    burstText: String?,
    burstRunning: Boolean,
    listState: LazyListState,
    onBurst: () -> Unit,
    onHeaderDrawn: (Long, Boolean) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()) {
        Header(state, burstText, onHeaderDrawn)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
            items(state.lines, key = { it.id }) { LineRow(it) }
        }
        Button(onClick = onBurst, modifier = Modifier.fillMaxWidth().padding(4.dp).heightIn(min = 52.dp)) {
            Text(stringResource(if (burstRunning) R.string.btn_burst_stop else R.string.btn_burst), fontSize = 18.sp)
        }
    }
}

@Composable
private fun Header(state: PickState, burstText: String?, onHeaderDrawn: (Long, Boolean) -> Unit) {
    val last = state.last
    val bg = when {
        last == null -> Color.White
        last.error -> ErrBg
        last.dup -> WarnBg
        else -> OkBg
    }
    val fg = when {
        last == null -> Color.Black
        last.error -> ErrFg
        last.dup -> WarnFg
        else -> OkFg
    }
    val title = when {
        !state.loaded -> stringResource(R.string.loading)
        last == null -> stringResource(R.string.header_ready)
        last.line == null -> stringResource(R.string.header_unknown, Gs.visible(last.code))
        last.dup -> stringResource(R.string.header_dup, last.line.name)
        else -> last.line.name
    }
    val seq = state.seq
    val loaded = state.loaded
    Column(
        Modifier
            .fillMaxWidth()
            .background(bg)
            // Замер: этот кадр рисует шапку со сканом seq.
            .drawWithContent {
                drawContent()
                onHeaderDrawn(seq, loaded)
            }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(title, color = fg, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (last?.line != null) {
            Text(stringResource(R.string.qty_format, last.line.fact, last.line.plan), color = fg, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        }
        if (loaded) {
            Text(stringResource(R.string.done_format, state.done, state.lines.size), color = Color.Black, fontSize = 16.sp)
        }
        if (burstText != null) Text(burstText, color = Color.Black, fontSize = 16.sp)
    }
    HorizontalDivider(thickness = 2.dp, color = Color.Black)
}

@Composable
private fun LineRow(line: LineUi) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (line.done) DoneBg else Color.White)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(line.name, color = Color.Black, fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.line_sub_format, line.article, line.barcode), color = SubFg, fontSize = 14.sp, maxLines = 1)
        }
        Text(stringResource(R.string.qty_format, line.fact, line.plan), color = Color.Black, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    }
    HorizontalDivider(color = Color(0xFFBDBDBD))
}
