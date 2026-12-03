package org.srx.manager.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.srx.manager.CenteredDialog
import org.srx.manager.GlassCard
import org.srx.manager.GlassTextButton
import org.srx.manager.RoundIconAction
import org.srx.manager.SrxTextField
import org.srx.manager.ui.component.ConfirmDeleteDialog
import org.srx.manager.ui.component.ShatterRow
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcons
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun PathInputDialog(
    show: Boolean,
    title: String,
    userId: String,
    placeholder: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    initialValue: String = "",
    allowRuleSyntax: Boolean = false,
    allowWildcards: Boolean = allowRuleSyntax,
    boundaryHint: String = "",
    confirmText: String = "添加",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
  var value by
      remember(show, initialValue, userId, allowRuleSyntax, allowWildcards) {
        mutableStateOf(
            pathTextFieldValue(normalizeEditablePathInput(initialValue, userId, allowRuleSyntax))
        )
      }
  CenteredDialog(
      title = title,
      summary = null,
      show = show,
      onDismiss = onDismiss,
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      SrxTextField(
          value = value,
          onValueChange = {
            value = normalizeEditablePathTextFieldValue(it, userId, allowRuleSyntax)
          },
          label = placeholder,
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
      )
      if (boundaryHint.isNotBlank()) {
        Text(
            boundaryHint,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
      }
      PathSuggestionBrowser(value.text, userId, onListDirectories) {
        value = pathTextFieldValue(it)
      }
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassTextButton("取消", onDismiss, modifier = Modifier.weight(1f))
        GlassTextButton(
            confirmText,
            { onConfirm(value.text) },
            modifier = Modifier.weight(1f),
            primary = true,
        )
      }
    }
  }
}

@Composable
private fun MappingInputDialog(
    show: Boolean,
    userId: String,
    packageName: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    initialRequest: String = "",
    initialTarget: String = "",
    confirmText: String = "添加",
    title: String = "添加路径映射",
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
  var from by
      remember(show, initialRequest, userId) {
        mutableStateOf(pathTextFieldValue(normalizeEditableMappingInput(initialRequest, userId)))
      }
  var to by
      remember(show, initialTarget, userId) {
        mutableStateOf(pathTextFieldValue(normalizeEditableMappingInput(initialTarget, userId)))
      }
  // 打开"修改"时如果原路径就在私有目录下，直接以「徽章 + 已切换图标」呈现，
  // 而不是先显示完整路径、点了开关才变。
  val startsWithPrivatePrefix: (String) -> Boolean = { text ->
    packageName.isNotBlank() && text.startsWith("Android/data/$packageName", ignoreCase = true)
  }
  var activeField by remember(show) { mutableStateOf<MappingField?>(null) }
  // 光标所在字段：只有聚焦时才显示"私有目录"开关。
  var focusedField by remember(show) { mutableStateOf<MappingField?>(null) }
  // 私有目录模式：输入框里只放相对子路径，真正的路径由前缀拼出来。
  var fromPrivate by
      remember(show, initialRequest) { mutableStateOf(startsWithPrivatePrefix(initialRequest)) }
  var toPrivate by
      remember(show, initialTarget) { mutableStateOf(startsWithPrivatePrefix(initialTarget)) }
  val canUsePrivate = packageName.isNotBlank()
  // 应用视角下的外部私有目录（公共存储里的相对路径）。
  val privatePrefix = "Android/data/$packageName/"
  fun effective(text: String, isPrivate: Boolean): String =
      if (isPrivate) privatePrefix + text.trimStart('/') else text
  fun splitBack(value: String): String = value.removePrefix(privatePrefix).trimStart('/')
  // 初始值如果在私有目录下，剥掉前缀后再进输入框，和徽章显示保持一致。
  androidx.compose.runtime.LaunchedEffect(show) {
    if (!show) return@LaunchedEffect
    if (fromPrivate) from = pathTextFieldValue(splitBack(from.text))
    if (toPrivate) to = pathTextFieldValue(splitBack(to.text))
  }
  // 手填/粘贴了完整私有目录路径时，自动切成"徽章 + 子路径"的形态，保持体验统一。
  fun detectPrivate(value: String): Pair<Boolean, String> {
    if (!canUsePrivate) return false to value
    val lower = value.lowercase()
    val prefixNoSlash = privatePrefix.trimEnd('/')
    return when {
      lower.startsWith(privatePrefix.lowercase()) -> true to value.substring(privatePrefix.length)
      lower.startsWith(prefixNoSlash.lowercase()) -> true to ""
      else -> false to value
    }
  }
  fun onFieldChange(
      raw: androidx.compose.ui.text.input.TextFieldValue,
      isPrivate: Boolean,
      setPrivate: (Boolean) -> Unit,
      setValue: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
  ) {
    val normalized = normalizeEditableMappingTextFieldValue(raw, userId)
    val (detected, rest) = detectPrivate(normalized.text)
    if (detected) {
      setPrivate(true)
      setValue(pathTextFieldValue(rest))
    } else {
      setValue(normalized)
    }
  }
  // 请求路径不允许直接用私有目录根（sanitize 会拒绝），私有模式下必须再填子路径——
  // 之前这里静默失败，表现就是"切换私有目录后保存没反应"。
  // 目标路径允许指向私有目录根，留空即「整个外部私有目录」，不做校验。
  val fromError = if (fromPrivate && from.text.isBlank()) "请继续选择或填写私有目录下的子路径" else null
  val canConfirm = fromError == null
  CenteredDialog(
      title = title,
      summary = null,
      show = show,
      onDismiss = onDismiss,
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      SrxTextField(
          value = from,
          onValueChange = {
            onFieldChange(it, fromPrivate, { v -> fromPrivate = v }, { v -> from = v })
          },
          label = "请求路径",
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
          // 焦点回调直接挂到 TextField 上（不再依赖「焦点事件冒泡到外层 Box」）。
          onFocusChanged = { focused ->
            if (focused) activeField = MappingField.From
            focusedField = if (focused) MappingField.From else null
          },
          leadingIcon =
              if (fromPrivate) {
                { privateBadge() }
              } else null,
          trailingIcon =
              privateToggle(
                  visible = focusedField == MappingField.From && canUsePrivate,
                  active = fromPrivate,
                  onToggle = {
                    fromPrivate = !fromPrivate
                    // 切到私有时徽章一出现就把输入框清空：两套坐标不通，留着的公共路径会被当成
                    // 私有子路径保存下去（例如 /storage/emulated/0/Download 变成 <私有目录>/Download）。
                    // 切回公共时同样清空，避免把私有子路径当成公共路径。
                    from = pathTextFieldValue("")
                  },
              ),
      )
      if (activeField == MappingField.From) {
        PathSuggestionBrowser(
            value = effective(from.text, fromPrivate),
            userId = userId,
            onListDirectories = onListDirectories,
            showParentEntry = !fromPrivate,
        ) {
          from = pathTextFieldValue(if (fromPrivate) splitBack(it) else it)
        }
      }
      SrxTextField(
          value = to,
          onValueChange = { onFieldChange(it, toPrivate, { v -> toPrivate = v }, { v -> to = v }) },
          label = "目标路径",
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
          onFocusChanged = { focused ->
            if (focused) activeField = MappingField.To
            focusedField = if (focused) MappingField.To else null
          },
          leadingIcon =
              if (toPrivate) {
                { privateBadge() }
              } else null,
          trailingIcon =
              privateToggle(
                  visible = focusedField == MappingField.To && canUsePrivate,
                  active = toPrivate,
                  onToggle = {
                    toPrivate = !toPrivate
                    // 与请求路径同一规则：切换模式即清空，旧文本不属于新坐标。
                    to = pathTextFieldValue("")
                  },
              ),
      )
      if (activeField == MappingField.To) {
        PathSuggestionBrowser(
            value = effective(to.text, toPrivate),
            userId = userId,
            onListDirectories = onListDirectories,
            showParentEntry = !toPrivate,
        ) {
          to = pathTextFieldValue(if (toPrivate) splitBack(it) else it)
        }
      }
      if (fromError != null) {
        Text(
            text = fromError,
            color = LocalSrxColorScheme.current.error,
            fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth(),
        )
      }
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassTextButton("取消", onDismiss, modifier = Modifier.weight(1f))
        GlassTextButton(
            confirmText,
            { onConfirm(effective(from.text, fromPrivate), effective(to.text, toPrivate)) },
            modifier = Modifier.weight(1f),
            primary = true,
            enabled = canConfirm,
        )
      }
    }
  }
}

/** 输入框左侧的"私有目录"徽章：表示这一格填的是相对私有目录的子路径。 */
@Composable
private fun privateBadge() {
  val accent = org.srx.manager.ui.theme.srxAccentColor()
  Text(
      text = "私有目录",
      color = accent,
      fontSize = 11.sp,
      fontWeight = FontWeight.Bold,
      modifier =
          // 左边离输入框边距 6dp，右边再留 8dp，否则徽章底色块会直接贴住后面的路径文字。
          Modifier.padding(start = 6.dp, end = 8.dp)
              .clip(RoundedCornerShape(8.dp))
              .background(accent.copy(alpha = 0.14f))
              .padding(horizontal = 9.dp, vertical = 3.dp),
  )
}

/** 输入框尾部的"私有目录"开关：只在光标落在这个输入框时出现，图标用循环箭头表示切换模式。 */
@Composable
private fun privateToggle(
    visible: Boolean,
    active: Boolean,
    onToggle: () -> Unit,
): (@Composable () -> Unit)? {
  if (!visible) return null
  val accent = org.srx.manager.ui.theme.srxAccentColor()
  return {
    Box(Modifier.padding(end = 10.dp)) {
      top.yukonga.miuix.kmp.basic.IconButton(
          onClick = onToggle,
          minWidth = 32.dp,
          minHeight = 32.dp,
          cornerRadius = 16.dp,
          backgroundColor = accent.copy(alpha = if (active) 0.2f else 0.1f),
      ) {
        top.yukonga.miuix.kmp.basic.Icon(
            // LeftSplitScreen2 = 未切换（普通路径），LeftSplitScreen1 = 已切换到私有目录。
            imageVector = if (active) SrxIcons.LeftSplitScreen1 else SrxIcons.LeftSplitScreen2,
            contentDescription = if (active) "退出应用私有目录" else "切换到应用私有目录",
            tint = accent,
            modifier = Modifier.size(18.dp),
        )
      }
    }
  }
}

@Composable
internal fun PathEditorCard(
    title: String,
    emptyHint: String,
    values: List<String>,
    addLabel: String,
    placeholder: String,
    userId: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    onAdd: (String) -> Unit,
    onUpdate: (String, String) -> Unit,
    onRemove: (String) -> Unit,
    allowRuleSyntax: Boolean = false,
    allowWildcards: Boolean = allowRuleSyntax,
    boundaryHint: String = "",
) {
  var showDialog by remember { mutableStateOf(false) }
  var editingValue by remember { mutableStateOf<String?>(null) }
  var pendingRemove by remember { mutableStateOf<String?>(null) }
  var shattering by remember { mutableStateOf<String?>(null) }
  GlassCard(insideMargin = PaddingValues(0.dp), shadowAlpha = 0.14f) {
    ConfigGroupHeader(title = title, addLabel = addLabel, onAdd = { showDialog = true })
    if (values.isEmpty()) {
      EmptyConfigHint(emptyHint)
    } else {
      values.forEachIndexed { index, value ->
        // 每行必须带 key：删除一条后后面的行会顶到前一个下标，没 key 就会复用上一条
        // 已经"碎掉"（进度 0）的组合状态——行还在、点得动，但整行看不见。
        androidx.compose.runtime.key(value) {
          ShatterRow(
              shattering = shattering == value,
              onFinished = {
                onRemove(value)
                shattering = null
              },
          ) {
            RuleRow(
                value = value,
                onEdit = { editingValue = value },
                onRemove = { pendingRemove = value },
            )
          }
        }
        if (index != values.lastIndex) ConfigDivider()
      }
    }
  }
  ConfirmDeleteDialog(
      show = pendingRemove != null,
      title = "删除$title",
      subject = pendingRemove.orEmpty(),
      onConfirm = {
        shattering = pendingRemove
        pendingRemove = null
      },
      onDismiss = { pendingRemove = null },
  )
  val editing = editingValue
  PathInputDialog(
      show = showDialog || editing != null,
      title = if (editing == null) addLabel else "编辑$title",
      userId = userId,
      placeholder = placeholder,
      onListDirectories = onListDirectories,
      initialValue = editing.orEmpty(),
      allowRuleSyntax = allowRuleSyntax,
      allowWildcards = allowWildcards,
      boundaryHint = boundaryHint,
      confirmText = if (editing == null) "添加" else "保存",
      onDismiss = {
        showDialog = false
        editingValue = null
      },
      onConfirm = {
        val oldValue = editing
        showDialog = false
        editingValue = null
        if (oldValue == null) onAdd(it) else onUpdate(oldValue, it)
      },
  )
}

@Composable
internal fun MappingEditorCard(
    mappings: Map<String, String>,
    userId: String,
    packageName: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    onAdd: (String, String) -> Unit,
    onUpdate: (String, String, String) -> Unit,
    onRemove: (String) -> Unit,
) {
  var showDialog by remember { mutableStateOf(false) }
  var editingMapping by remember { mutableStateOf<Pair<String, String>?>(null) }
  var pendingRemove by remember { mutableStateOf<String?>(null) }
  var shattering by remember { mutableStateOf<String?>(null) }
  GlassCard(insideMargin = PaddingValues(0.dp), shadowAlpha = 0.14f) {
    ConfigGroupHeader(title = "路径映射", addLabel = "添加路径映射", onAdd = { showDialog = true })
    Text(
        "请求路径和目标路径都按应用视角填写，可使用相对路径或绝对路径；请求路径不能直接使用应用私有目录根路径，目标路径可以使用内部路径根目录。未命中的公共路径仍进入应用沙盒。",
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )
    if (mappings.isEmpty()) {
      EmptyConfigHint("例如 Download/Cache -> /data/user/0/应用包名/files/Cache")
    } else {
      mappings.entries.forEachIndexed { index, (request, target) ->
        // 同 values：缺 key 时删掉一条会让下一条复用"已碎"状态（不可见但可点）。
        androidx.compose.runtime.key(request) {
          ShatterRow(
              shattering = shattering == request,
              onFinished = {
                onRemove(request)
                shattering = null
              },
          ) {
            MappingRow(
                request = request,
                target = target,
                onEdit = { editingMapping = request to target },
                onRemove = { pendingRemove = request },
            )
          }
        }
        if (index != mappings.size - 1) ConfigDivider()
      }
    }
  }
  ConfirmDeleteDialog(
      show = pendingRemove != null,
      title = "删除路径映射",
      subject = pendingRemove.orEmpty(),
      onConfirm = {
        shattering = pendingRemove
        pendingRemove = null
      },
      onDismiss = { pendingRemove = null },
  )
  val editing = editingMapping
  MappingInputDialog(
      show = showDialog || editing != null,
      userId = userId,
      packageName = packageName,
      onListDirectories = onListDirectories,
      initialRequest = editing?.first.orEmpty(),
      initialTarget = editing?.second.orEmpty(),
      confirmText = if (editing == null) "添加" else "保存",
      title = if (editing == null) "添加路径映射" else "修改路径映射",
      onDismiss = {
        showDialog = false
        editingMapping = null
      },
      onConfirm = { from, to ->
        val oldRequest = editing?.first
        showDialog = false
        editingMapping = null
        if (oldRequest == null) onAdd(from, to) else onUpdate(oldRequest, from, to)
      },
  )
}

@Composable
internal fun ConfigGroupHeader(
    title: String,
    addLabel: String,
    onAdd: () -> Unit,
    addIcon: ImageVector = SrxIcons.Add,
) {
  Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
        text = title,
        modifier = Modifier.weight(1f),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Black,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    // 与列表图标同一形状（圆角方块），之前这里的加号是圆形，和行内图标不统一。
    RowIconAction(
        icon = addIcon,
        contentDescription = addLabel,
        onClick = onAdd,
    )
  }
  ConfigDivider()
}

@Composable
internal fun ConfigDivider(startInset: Dp = 0.dp, endInset: Dp = 0.dp) {
  // COUI 的分隔线从图标右缘起画（Eta CouiIconDivider），Miuix 沿用调用方给的缩进。
  val effectiveStart =
      if (isSrxThemeCoui()) startInset + SrxRowMetrics.iconSize() + SrxRowMetrics.itemSpacing()
      else startInset
  Box(
      Modifier.fillMaxWidth()
          .padding(start = effectiveStart, end = endInset)
          .height(1.dp)
          .background(
              MiuixTheme.colorScheme.onSurface.copy(
                  alpha = if (isSrxDarkTheme()) 0.035f else 0.045f
              )
          ),
  )
}

@Composable
internal fun EmptyConfigHint(text: String) {
  Text(
      text = text,
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
      fontSize = 12.sp,
      lineHeight = 18.sp,
      textAlign = TextAlign.Center,
  )
}

@Composable
private fun RuleRow(
    value: String,
    onEdit: () -> Unit,
    onRemove: (String) -> Unit,
) {
  Row(
      modifier =
          Modifier.fillMaxWidth()
              .clickable(onClick = onEdit)
              .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
        text = value,
        modifier = Modifier.weight(1f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color =
            if (value.startsWith("!")) {
              MiuixTheme.colorScheme.error
            } else {
              MiuixTheme.colorScheme.onSurface
            },
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )
    RoundIconAction(
        SrxIcons.Close,
        "删除",
        { onRemove(value) },
        danger = true,
        size = 34.dp,
        iconSize = 17.dp,
    )
  }
}

@Composable
private fun MappingRow(
    request: String,
    target: String,
    onEdit: () -> Unit,
    onRemove: (String) -> Unit,
) {
  Row(
      modifier =
          Modifier.fillMaxWidth()
              .clickable(onClick = onEdit)
              .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
        request,
        modifier = Modifier.weight(0.38f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )
    Text(
        "→",
        color = MiuixTheme.colorScheme.primary,
        fontSize = 15.sp,
        lineHeight = 18.sp,
    )
    Text(
        target,
        modifier = Modifier.weight(0.62f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color = MiuixTheme.colorScheme.onSurface,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )
    RoundIconAction(
        SrxIcons.Close,
        "删除",
        { onRemove(request) },
        danger = true,
        size = 34.dp,
        iconSize = 17.dp,
    )
  }
}
