package com.atlas.app.ui.components

import com.atlas.app.tr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun PasswordField(
  value: String,
  onValueChange: (String) -> Unit,
  label: String,
  modifier: Modifier = Modifier,
  supportingText: String? = null,
  enabled: Boolean = true,
  singleLine: Boolean = true,
  keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
) {
  var visible by remember { mutableStateOf(false) }
  val tint = MaterialTheme.colorScheme.onSurfaceVariant
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(label) },
    supportingText = supportingText?.let { { Text(it) } },
    singleLine = singleLine,
    enabled = enabled,
    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
    keyboardOptions = keyboardOptions,
    trailingIcon = {
      IconButton(onClick = { visible = !visible }) {
        Canvas(Modifier.size(22.dp)) {
          val stroke = 1.8.dp.toPx()
          val w = size.width
          val h = size.height
          val color = tint
          drawOval(
            color = color,
            topLeft = Offset(w * 0.06f, h * 0.22f),
            size = Size(w * 0.88f, h * 0.56f),
            style = Stroke(stroke),
          )
          drawCircle(color = color, radius = h * 0.15f, center = Offset(w / 2f, h / 2f))
          if (!visible) {
            drawLine(
              color = color,
              start = Offset(w * 0.12f, h * 0.88f),
              end = Offset(w * 0.88f, h * 0.12f),
              strokeWidth = stroke,
            )
          }
        }
      }
    },
    modifier = modifier,
  )
}
