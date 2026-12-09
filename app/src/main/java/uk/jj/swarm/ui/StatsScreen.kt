package uk.jj.swarm.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import kotlinx.coroutines.delay
import uk.jj.swarm.Fmt
import uk.jj.swarm.Stats

/** Swarm TV: totals, ratio and a chart of the last 12 months. Everything is counted on the phone and goes nowhere. */
@Composable
fun StatsScreen(nav: NavHostController) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(2000); tick++ } }
    var resetting by remember { mutableStateOf(false) }
    val months = remember(tick) { Stats.months(12) }
    val down = remember(tick) { Stats.allDown() }
    val up = remember(tick) { Stats.allUp() }
    BackPage("Stats", { nav.popBackStack() }, actions = { IconButton(onClick = { resetting = true }) { Icon(Icons.Filled.RestartAlt, "Reset the stats") } }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Tile("Downloaded", Fmt.size(down), Modifier.weight(1f))
                Tile("Uploaded", Fmt.size(up), Modifier.weight(1f))
                Tile("Ratio", if (down > 0) "%.2f".format(up.toDouble() / down) else "–", Modifier.weight(1f))
            }
            val m = months.last()
            Text("This month: ${Fmt.size(m.down)} down, ${Fmt.size(m.up)} up", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
            SectionTitle(null, "Last 12 months")
            val dlCol = MaterialTheme.colorScheme.primary; val ulCol = MaterialTheme.colorScheme.tertiary; val grid = MaterialTheme.colorScheme.outlineVariant
            val top = maxOf(1L, months.maxOf { maxOf(it.down, it.up) })
            Canvas(Modifier.fillMaxWidth().height(180.dp).padding(horizontal = 22.dp)) {
                val slot = size.width / months.size; val bw = slot * 0.32f
                drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), 2f)
                months.forEachIndexed { i, mo ->
                    val x = i * slot + slot * 0.15f
                    val hd = size.height * mo.down / top; val hu = size.height * mo.up / top
                    if (hd > 0) drawRoundRect(dlCol, Offset(x, size.height - hd), Size(bw, hd), CornerRadius(6f))
                    if (hu > 0) drawRoundRect(ulCol, Offset(x + bw + slot * 0.04f, size.height - hu), Size(bw, hu), CornerRadius(6f))
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp)) { months.forEach { Text(it.label.take(1), fontSize = 11.sp, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)) } }
            Row(Modifier.padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(Modifier.size(12.dp), shape = RoundedCornerShape(3.dp), color = dlCol) {}; Text("  Downloaded    ", fontSize = 13.sp)
                Surface(Modifier.size(12.dp), shape = RoundedCornerShape(3.dp), color = ulCol) {}; Text("  Uploaded", fontSize = 13.sp)
            }
            months.reversed().filter { it.down > 0 || it.up > 0 }.forEach { mo ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp)) {
                    Text(mo.label + " " + mo.key.take(4), fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("↓ ${Fmt.size(mo.down)}   ↑ ${Fmt.size(mo.up)}", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val since = Stats.since()
            Text(if (since > 0) "Counted on this phone since ${java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.UK).format(java.util.Date(since))}. Nothing is sent anywhere." else "Nothing counted yet. Totals build up as you download and seed. Nothing is sent anywhere.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp))
        }
    }
    if (resetting) AlertDialog(onDismissRequest = { resetting = false }, title = { Text("Reset the stats?") }, text = { Text("All the totals go back to zero. Your torrents and files are not touched.") },
        confirmButton = { TextButton(onClick = { Stats.reset(); resetting = false; tick++ }) { Text("Reset") } }, dismissButton = { TextButton(onClick = { resetting = false }) { Text("Cancel") } })
}

@Composable
private fun Tile(label: String, value: String, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 14.dp)) {
            Text(value, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
