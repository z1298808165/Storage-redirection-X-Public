package org.srx.manager.ui.component

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.flow.collect

/**
 * 把项目现有的受控 String 输入桥接到 Miuix 0.9.5 的 `TextFieldState` API。
 *
 * 输入变化先回调宿主，再在下一帧按宿主接受的值校准；这样同步的长度限制、路径归一化 与非同步写入都仍以宿主持有的值作为唯一真值源。
 */
@Composable
internal fun rememberSyncedTextFieldState(
    value: String,
    onValueChange: (String) -> Unit,
): TextFieldState {
  val state = rememberTextFieldState(initialText = value)
  val latestValue = rememberUpdatedState(value)
  val latestOnValueChange = rememberUpdatedState(onValueChange)
  LaunchedEffect(state, value) {
    if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
  }
  LaunchedEffect(state) {
    snapshotFlow { state.text.toString() }
        .collect { next ->
          if (next != latestValue.value) {
            latestOnValueChange.value(next)
            withFrameNanos {}
            val accepted = latestValue.value
            if (state.text.toString() != accepted) state.setTextAndPlaceCursorAtEnd(accepted)
          }
        }
  }
  return state
}

/** [TextFieldValue] 版本保留选区，供路径映射等需要归一化后仍维持光标位置的输入使用。 */
@Composable
internal fun rememberSyncedTextFieldState(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
): TextFieldState {
  val state = rememberTextFieldState(initialText = value.text, initialSelection = value.selection)
  val latestValue = rememberUpdatedState(value)
  val latestOnValueChange = rememberUpdatedState(onValueChange)
  LaunchedEffect(state, value) {
    if (state.text.toString() != value.text || state.selection != value.selection) {
      state.edit {
        replace(0, length, value.text)
        selection = value.selection
      }
    }
  }
  LaunchedEffect(state) {
    snapshotFlow { TextFieldValue(state.text.toString(), state.selection) }
        .collect { next ->
          if (next != latestValue.value) {
            latestOnValueChange.value(next)
            withFrameNanos {}
            val accepted = latestValue.value
            if (state.text.toString() != accepted.text || state.selection != accepted.selection) {
              state.edit {
                replace(0, length, accepted.text)
                selection = accepted.selection
              }
            }
          }
        }
  }
  return state
}
