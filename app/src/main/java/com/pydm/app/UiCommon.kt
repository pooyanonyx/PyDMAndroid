package com.pydm.app

import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

val AppColors = darkColorScheme(
    primary = Color(0xFF4C8DFF), onPrimary = Color.White,
    background = Color(0xFF14161A), onBackground = Color(0xFFE7EAF0),
    surface = Color(0xFF1B1E24), onSurface = Color(0xFFE7EAF0),
    surfaceVariant = Color(0xFF242832), onSurfaceVariant = Color(0xFF8D95A6),
    error = Color(0xFFEE6270), outline = Color(0xFF2E3340)
)

val Green = Color(0xFF34C88A)
val Amber = Color(0xFFF2A93B)
val Red = Color(0xFFEE6270)

fun fmtWhen(ms: Long): String =
    SimpleDateFormat("EEE dd MMM, HH:mm", Locale.getDefault()).format(Date(ms))

@Composable
fun Title(text: String) = Text(text, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 4.dp))

@Composable
fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange)
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun Field(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier.fillMaxWidth(),
    singleLine: Boolean = true, number: Boolean = false, minLines: Int = 1
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, modifier = modifier,
        singleLine = singleLine, minLines = minLines,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default
    )
}

@Composable
fun Drop(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (label.isNotEmpty()) Text("$label ", style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(options.firstOrNull { it.first == selected }?.second ?: selected) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (k, v) -> DropdownMenuItem(text = { Text(v) }, onClick = { onSelect(k); open = false }) }
            }
        }
    }
}

@Composable
fun Btn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true) {
    if (primary) Button(onClick, modifier, enabled = enabled) { Text(text) }
    else OutlinedButton(onClick, modifier, enabled = enabled) { Text(text) }
}

class ScheduleState {
    var at by mutableLongStateOf(0L)
    fun millis(): Long = if (at > System.currentTimeMillis()) at else 0L
    fun reset() { at = 0L }
}

/** "Start at…" selector: now / in 30 min / 1 h / 3 h / next 02:00 / tomorrow 08:00 / custom time. */
@Composable
fun SchedulePicker(s: ScheduleState) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("شروع: ", style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { open = true }) {
                Text(if (s.millis() > 0) fmtWhen(s.at) else "همین حالا")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                fun set(ms: Long) { s.at = ms; open = false }
                val now = System.currentTimeMillis()
                DropdownMenuItem(text = { Text("همین حالا") }, onClick = { set(0) })
                DropdownMenuItem(text = { Text("۳۰ دقیقه بعد") }, onClick = { set(now + 30 * 60_000) })
                DropdownMenuItem(text = { Text("۱ ساعت بعد") }, onClick = { set(now + 60 * 60_000) })
                DropdownMenuItem(text = { Text("۳ ساعت بعد") }, onClick = { set(now + 180 * 60_000) })
                DropdownMenuItem(text = { Text("ساعت ۰۲:۰۰ بعدی") }, onClick = { set(nextAt(2, 0)) })
                DropdownMenuItem(text = { Text("فردا ۰۸:۰۰") }, onClick = {
                    val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1); set(Calendar.HOUR_OF_DAY, 8); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }
                    set(c.timeInMillis)
                })
                DropdownMenuItem(text = { Text("ساعت دلخواه…") }, onClick = {
                    open = false
                    TimePickerDialog(ctx, { _, h, m -> s.at = nextAt(h, m) }, 22, 0, true).show()
                })
            }
        }
    }
}

fun nextAt(hour: Int, minute: Int): Long {
    val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    if (c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
    return c.timeInMillis
}
