package org.srx.manager.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonDefaults
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text as CouiText
import org.srx.manager.CenteredDialog
import org.srx.manager.GlassCard
import org.srx.manager.RoundIconAction
import org.srx.manager.SectionTitle
import org.srx.manager.SettingGroup
import org.srx.manager.SrxDialogButton
import org.srx.manager.SrxDialogButtonRole
import org.srx.manager.SrxProgressiveListPage
import org.srx.manager.data.AppConfig
import org.srx.manager.data.ConfigDir
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.EbpfMonitorState
import org.srx.manager.data.GlobalConfig
import org.srx.manager.data.UiPreferences
import org.srx.manager.data.parseMonitorBackendReason
import org.srx.manager.srxSuccessColor
import org.srx.manager.ui.AppUiState
import org.srx.manager.ui.component.ShatterRow
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.SrxShapes
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun BackupActionButton(
    text: String,
    icon: SrxIcon,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  if (isSrxThemeCoui()) {
    val dark = isSrxDarkTheme()
    CouiButton(
        modifier = modifier.height(46.dp),
        onClick = onClick,
        style = CouiButtonStyle.Secondary,
        colors =
            CouiButtonDefaults.secondaryColors(dark)
                .copy(
                    surface = tint.copy(alpha = if (dark) 0.18f else 0.14f),
                    content = tint,
                    disabledSurface = tint.copy(alpha = 0.07f),
                    disabledContent = tint.copy(alpha = 0.38f),
                ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
      // 全尺寸 46dp 胶囊按钮沿用 COUI 官方 Button 的 20dp 图标档。
      SrxThemeIcon(
          icon = icon,
          contentDescription = null,
          tint = tint,
          modifier = Modifier.size(20.dp),
      )
      Spacer(Modifier.width(8.dp))
      CouiText(text = text, kind = CouiTextKind.Button, color = tint, maxLines = 1)
    }
    return
  }
  val label: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
    SrxThemeIcon(
        icon = icon,
        contentDescription = text,
        tint = tint,
        modifier = Modifier.size(17.dp),
    )
    Spacer(Modifier.width(8.dp))
    Text(
        text,
        color = tint,
        fontSize = 13.sp,
        fontWeight = FontWeight.Black,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
  top.yukonga.miuix.kmp.basic.Button(
      onClick = onClick,
      modifier = modifier,
      cornerRadius = 16.dp,
      minWidth = 0.dp,
      minHeight = 46.dp,
      colors =
          top.yukonga.miuix.kmp.basic.ButtonDefaults.buttonColors(
              color = tint.copy(alpha = 0.14f),
              contentColor = tint,
          ),
      insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
      content = label,
  )
}

@Composable
internal fun SettingsScreen(
    state: AppUiState,
    prefs: UiPreferences,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onGlobal: (GlobalConfig) -> Unit,
    onSaveTemplate: (ConfigTemplate) -> Unit,
    onDeleteTemplate: (String) -> Unit,
    onOpenTheme: () -> Unit,
    onBackupExport: () -> Unit,
    onBackupImport: () -> Unit,
    onDiagnosticExport: () -> Unit,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
) {
  val global = state.dashboard.globalConfig
  var deleteTemplate by remember { mutableStateOf<ConfigTemplate?>(null) }
  var shatteringTemplateId by remember { mutableStateOf<String?>(null) }
  var editingTemplate by remember { mutableStateOf<ConfigTemplate?>(null) }
  var showAutoTemplatePicker by remember { mutableStateOf(false) }
  var showAutoTemplateEmptyEnable by remember { mutableStateOf(false) }
  var showAutoTemplateEmptyInfo by remember { mutableStateOf(false) }
  /** 待确认的监视采集方式切换目标；确认弹窗的「确认切换」真正写回配置。 */
  var pendingMonitorBackend by remember { mutableStateOf<String?>(null) }
  val autoTemplateInUseId = global.autoEnableNewAppsTemplateId
  val autoTemplate =
      remember(state.templates, global.autoEnableNewAppsTemplateId) {
        state.templates.firstOrNull { it.id == global.autoEnableNewAppsTemplateId }
      }
  fun updateAutoEnable(checked: Boolean) {
    if (!checked) {
      onGlobal(global.copy(autoEnableRedirectForNewApps = false))
      return
    }
    when {
      global.autoEnableNewAppsTemplateId.isNotBlank() ->
          onGlobal(global.copy(autoEnableRedirectForNewApps = true))
      state.templates.isEmpty() -> showAutoTemplateEmptyEnable = true
      else -> showAutoTemplatePicker = true
    }
  }
  fun openAutoTemplatePicker() {
    if (state.templates.isEmpty() && global.autoEnableNewAppsTemplateId.isBlank()) {
      showAutoTemplateEmptyInfo = true
    } else {
      showAutoTemplatePicker = true
    }
  }
  fun newTemplateDraft() =
      ConfigTemplate(
          id = "template-${System.currentTimeMillis()}",
          name = "新配置模板",
          config = AppConfig(users = mapOf(state.selectedUser to DisabledDefaultProfile)),
      )
  SrxProgressiveListPage(
      title = "设置",
      bottomPadding = bottomPadding,
      verticalArrangement = Arrangement.spacedBy(SrxRowMetrics.groupSpacing()),
      actions = {
        RoundIconAction(
            icon = SrxIcon.File,
            contentDescription = "导出日志包",
            onClick = onDiagnosticExport,
        )
      },
  ) {
    item {
      SectionTitle("模块设置")
      SettingGroup() {
        item {
          CompactSwitchRow(
              title = "文件监视",
              // 和底栏「监视」同一颗图标，保持统一。
              icon = SrxIcon.Notes,
              checked = global.fileMonitorEnabled,
              onCheckedChange = { onGlobal(global.copy(fileMonitorEnabled = it)) },
          )
        }
        item {
          org.srx.manager.SrxDropdownRow(
              title = "监视采集方式",
              items = listOf("inotify（默认）", "eBPF"),
              selectedIndex = if (global.monitorBackend == "ebpf") 1 else 0,
              onSelectedIndexChange = { index ->
                val target = if (index == 1) "ebpf" else "inotify"
                if (target != global.monitorBackend) pendingMonitorBackend = target
              },
              startAction = { SettingsRowIcon(SrxIcon.Tune) },
          )
        }
        // 实际生效后端只在配置为 eBPF 时才有展示价值（inotify 恒为 inotify）；
        // 行数保持恒定，显隐在行内判断：分组的 item 增删不可靠（关闭开关后行不消失）。
        item {
          if (global.monitorBackend == "ebpf") {
            MonitorBackendStatusLine(state = state.dashboard.monitorBackendState)
          }
        }
        item {
          CompactSwitchRow(
              title = "Fuse Fixer",
              icon = SrxIcon.Security2,
              checked = global.fuseFixEnabled,
              onCheckedChange = { onGlobal(global.copy(fuseFixEnabled = it)) },
          )
        }
        item {
          CompactSwitchRow(
              title = "详细日志",
              icon = SrxIcon.File,
              checked = global.verboseLoggingEnabled,
              onCheckedChange = { onGlobal(global.copy(verboseLoggingEnabled = it)) },
          )
        }
        item {
          CompactSwitchRow(
              title = "新应用自动重定向",
              icon = SrxIcon.ToggleControlShortcut,
              checked = global.autoEnableRedirectForNewApps,
              onCheckedChange = ::updateAutoEnable,
              showDivider = !global.autoEnableRedirectForNewApps,
          )
        }
        // 行数保持恒定，显隐在行内判断：分组的 item 增删不可靠（关闭开关后行不消失）。
        item {
          if (global.autoEnableRedirectForNewApps) {
            AutoRedirectTemplateStatusRow(
                template = autoTemplate,
                templateId = global.autoEnableNewAppsTemplateId,
                fallbackNoticeId = state.autoTemplateFallbackNoticeId,
                onClick = ::openAutoTemplatePicker,
            )
          }
        }
        item {
          CompactSwitchRow(
              title = "配置操作即时保存",
              icon = SrxIcon.Update,
              checked = global.appConfigAutoSave,
              onCheckedChange = { onGlobal(global.copy(appConfigAutoSave = it)) },
              showDivider = false,
          )
        }
      }
    }
    item {
      SectionTitle("外观")
      SettingGroup() {
        item {
          SettingSelectRow(
              title = "主题与外观",
              leading = { SettingsRowIcon(SrxIcon.Background) },
              value = themeModeLabel(prefs.themeMode),
              onClick = onOpenTheme,
              showDivider = false,
          )
        }
      }
    }
    item {
      SectionTitle("配置模板")
      // 这一格不能走 SettingGroup：分组的 content 是「组合期先把 item{} 收进列表、之后再逐个渲染」
      // 的写法，模板库又恰好会从空变成非空（分支切换 + 行数变化）。行数一样时分组会被整块跳过，
      // 于是加完第一条模板后这里还停在「还没有配置模板」，或者只留下一块点得动却看不见的区域。
      // 改用 GlassCard 直接渲染：内容跟随 state 正常重组；同时去掉内层 LazyColumn——外层页面
      // 本身就是 LazyColumn，竖直方向再套一层滚动对刷新没有好处，模板多了也应该由页面整体滚动。
      GlassCard(insideMargin = PaddingValues(0.dp)) {
        // COUI 的 GlassCard 只画圆角底、不裁剪内容（原来的 CardListGroup 会裁），
        // 行按压时的高光就会压过卡片圆角。这里自己裁一层，把观感对齐回去。
        // 副作用是有意的：删除时的破碎粒子也收在卡片内，不再飞落到相邻卡片上。
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(SrxShapes.card))) {
          ConfigGroupHeader(
              "模板库",
              addLabel = "添加配置模板",
              onAdd = { editingTemplate = newTemplateDraft() },
              // 这里是"新建一条模板"（会打开编辑弹窗），用文档+笔的 CopyEditPoint；
              // 路径映射那种"再加一行输入"仍用加号（默认值）。
              addIcon = SrxIcon.CopyEdit,
          )
          if (state.templates.isEmpty()) {
            EmptyConfigHint("还没有配置模板，可从应用配置页保存当前配置为模板")
          } else {
            val templates = state.templates
            templates.forEachIndexed { index, template ->
              // 每行必须带 key：删掉一条后，后面的行会顶到前一个下标上，没有 key 就会复用
              // 上一条（已碎掉、进度 0）的组合状态，表现为行还在、点得动，但整行看不见。
              key(template.id) {
                ShatterRow(
                    shattering = shatteringTemplateId == template.id,
                    onFinished = {
                      onDeleteTemplate(template.id)
                      shatteringTemplateId = null
                    },
                ) {
                  TemplateManageRow(
                      template = template,
                      onEdit = { editingTemplate = template },
                      onDelete = { deleteTemplate = template },
                  )
                }
                if (index != templates.lastIndex) ConfigDivider()
              }
            }
          }
        }
      }
    }
    item {
      SectionTitle("权限")
      SettingGroup(insideMargin = PaddingValues(16.dp)) {
        // 非行内容也必须进 item{}：分组只渲染 item 里的内容，
        // 直接写在这里会落到卡片之外（表现为"文本在卡片下方"）。
        item {
          Column {
            Text(
                text = if (state.rootGranted) "root 权限已授予" else "未获得 root 权限",
                color =
                    if (state.rootGranted) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.error,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "路径补全优先使用 root 读取目录；模块状态、配置读写、日志读取和备份还原等管理操作也依赖 root 执行。",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
          }
        }
      }
    }
    item {
      SectionTitle("备份还原")
      SettingGroup(insideMargin = PaddingValues(12.dp)) {
        item {
          Column {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              BackupActionButton(
                  text = "备份",
                  icon = SrxIcon.Download,
                  tint = MiuixTheme.colorScheme.primary,
                  onClick = onBackupExport,
                  modifier = Modifier.weight(1f),
              )
              BackupActionButton(
                  text = "还原",
                  icon = SrxIcon.Import,
                  tint = srxSuccessColor(),
                  onClick = onBackupImport,
                  modifier = Modifier.weight(1f),
              )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "备份会导出一个可传播的单文件，包含全局设置、所有应用配置、配置模板、文件监视过滤、外观偏好和检查更新设置；还原前会校验格式、模块标识和配置字段。",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
            Spacer(Modifier.height(12.dp))
            Text("配置文件路径", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                "$ConfigDir/",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            )
          }
        }
      }
    }
  }
  AutoTemplatePickerDialog(
      show = showAutoTemplatePicker,
      templates = state.templates,
      currentTemplateId = global.autoEnableNewAppsTemplateId,
      onDismiss = { showAutoTemplatePicker = false },
      onPick = { templateId ->
        showAutoTemplatePicker = false
        onGlobal(
            global.copy(
                autoEnableRedirectForNewApps = true,
                autoEnableNewAppsTemplateId = templateId,
            )
        )
      },
  )
  CenteredDialog(
      title = "没有配置模板",
      summary = "当前还没有配置模板。继续开启后，新安装应用会默认只开启重定向，不会附加允许路径、沙盒路径或映射规则。",
      show = showAutoTemplateEmptyEnable,
      onDismiss = { showAutoTemplateEmptyEnable = false },
      actions =
          listOf(
              SrxDialogButton("取消", { showAutoTemplateEmptyEnable = false }),
              SrxDialogButton(
                  "继续开启",
                  {
                    showAutoTemplateEmptyEnable = false
                    onGlobal(
                        global.copy(
                            autoEnableRedirectForNewApps = true,
                            autoEnableNewAppsTemplateId = "",
                        )
                    )
                  },
                  SrxDialogButtonRole.Primary,
              ),
          ),
  )
  CenteredDialog(
      title = "没有可选模板",
      summary = "模板库为空，新安装应用会默认只开启重定向。可以先在配置模板中添加模板，再回来选择。",
      show = showAutoTemplateEmptyInfo,
      onDismiss = { showAutoTemplateEmptyInfo = false },
      actions =
          listOf(
              SrxDialogButton(
                  "知道了",
                  { showAutoTemplateEmptyInfo = false },
                  SrxDialogButtonRole.Primary,
              )
          ),
  )
  pendingMonitorBackend?.let { target ->
    CenteredDialog(
        title = "切换监视采集方式",
        show = true,
        onDismiss = { pendingMonitorBackend = null },
        actions =
            listOf(
                SrxDialogButton("取消", { pendingMonitorBackend = null }),
                SrxDialogButton(
                    "确认切换",
                    {
                      pendingMonitorBackend = null
                      onGlobal(global.copy(monitorBackend = target))
                    },
                    SrxDialogButtonRole.Primary,
                ),
            ),
    ) {
      Column(Modifier.fillMaxWidth()) {
        Text(
            "切换后文件监视将改用${if (target == "ebpf") "eBPF" else "inotify"}采集记录：",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        Spacer(Modifier.height(10.dp))
        MonitorBackendCompareTable()
        Spacer(Modifier.height(8.dp))
        Text(
            "切换即时生效（秒级过渡）",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 11.sp,
            lineHeight = 15.sp,
        )
      }
    }
  }
  editingTemplate?.let { template ->
    TemplateEditorDialog(
        template = template,
        userId = state.selectedUser,
        onListDirectories = onListDirectories,
        onDismiss = { editingTemplate = null },
        onSave = {
          onSaveTemplate(it)
          editingTemplate = null
        },
    )
  }
  deleteTemplate?.let { template ->
    val templateInUse = template.id == autoTemplateInUseId
    CenteredDialog(
        title = if (templateInUse) "不能删除模板" else "删除模板",
        summary =
            if (templateInUse) {
              "该模板正用于新应用自动配置，不能删除。"
            } else {
              "确认删除模板“${template.name}”？"
            },
        show = true,
        onDismiss = { deleteTemplate = null },
        actions =
            if (templateInUse) {
              listOf(
                  SrxDialogButton(
                      "知道了",
                      { deleteTemplate = null },
                      SrxDialogButtonRole.Primary,
                  )
              )
            } else {
              listOf(
                  SrxDialogButton("取消", { deleteTemplate = null }),
                  SrxDialogButton(
                      "删除",
                      {
                        shatteringTemplateId = template.id
                        deleteTemplate = null
                      },
                      SrxDialogButtonRole.Danger,
                  ),
              )
            },
    )
  }
}

/** 后端状态行的语义级别；具体颜色留在 Composable 里按主题取。 */
internal enum class MonitorBackendSeverity {
  /** 状态文件缺失或内容无法识别。 */
  Unknown,
  /** 正在启动：切换后的短暂过渡态，不是失败。 */
  Starting,
  /** eBPF 全部关键钩子可用。 */
  Healthy,
  /** 会话在跑但关键钩子有缺口。 */
  Degraded,
  /** 已回退 inotify。 */
  Fallback,
}

/** 状态行要显示的文案与级别。 */
internal data class MonitorBackendStatusText(
    val text: String,
    val severity: MonitorBackendSeverity,
)

/**
 * 「监视采集方式」实际生效状态行的文案映射。
 *
 * 早期实现把所有非 running 一律显示成"已回退 inotify（内核不支持 kprobe）"：切换后 状态文件还没被新会话覆盖（仍是 `stopped
 * reason=config_switch`）时会先报"设备不支持"， 几秒后刷成 `ok` 又显示"实际生效：eBPF"，用户看到的就是自相矛盾的两次提示。探针残留
 * （`stale_probes`）与具体 errno 也会被同样误报成"内核能力缺失"。所以必须按 `reason` 分流，只有 `no_tracefs` 才是真正的内核缺能力。
 */
internal fun monitorBackendStatusText(state: EbpfMonitorState?): MonitorBackendStatusText {
  if (state == null) {
    return MonitorBackendStatusText("实际生效：未知（尚未读到 daemon 状态）", MonitorBackendSeverity.Unknown)
  }
  if (state.running) {
    return if (state.degraded) {
      MonitorBackendStatusText(
          "实际生效：eBPF（部分关键钩子缺失，记录可能不全）",
          MonitorBackendSeverity.Degraded,
      )
    } else {
      MonitorBackendStatusText("实际生效：eBPF", MonitorBackendSeverity.Healthy)
    }
  }
  // reason 为空时回读 detail：调用方只填 detail 也不会让文案退化成"未知原因"。
  val reason = state.reason.ifBlank { parseMonitorBackendReason(state.detail) }
  return when {
    reason == "config_switch" ->
        MonitorBackendStatusText("实际生效：eBPF 启动中…", MonitorBackendSeverity.Starting)
    reason == "no_tracefs" ->
        MonitorBackendStatusText(
            "实际生效：已回退 inotify（内核缺少 tracefs，无法挂 kprobe）",
            MonitorBackendSeverity.Fallback,
        )
    reason == "stale_probes" ->
        MonitorBackendStatusText(
            "实际生效：已回退 inotify（旧探针残留未清干净，重新切换或重启模块可再试）",
            MonitorBackendSeverity.Fallback,
        )
    reason == "thread_exit" ->
        MonitorBackendStatusText(
            "实际生效：已回退 inotify（eBPF 采集线程已退出）",
            MonitorBackendSeverity.Fallback,
        )
    reason.startsWith("errno_") ->
        MonitorBackendStatusText(
            "实际生效：已回退 inotify（挂载 kprobe 失败 errno=${reason.removePrefix("errno_")}）",
            MonitorBackendSeverity.Fallback,
        )
    else ->
        MonitorBackendStatusText(
            "实际生效：已回退 inotify（状态：${state.detail.ifBlank { "未知" }}）",
            MonitorBackendSeverity.Fallback,
        )
  }
}

/** 「监视采集方式」配置为 eBPF 时的实际生效状态行。 */
@Composable
private fun MonitorBackendStatusLine(state: EbpfMonitorState?) {
  val status = monitorBackendStatusText(state)
  val color =
      when (status.severity) {
        MonitorBackendSeverity.Healthy -> srxSuccessColor()
        MonitorBackendSeverity.Starting,
        MonitorBackendSeverity.Unknown -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        MonitorBackendSeverity.Degraded,
        MonitorBackendSeverity.Fallback -> MiuixTheme.colorScheme.error
      }
  Text(
      status.text,
      color = color,
      fontSize = 12.sp,
      lineHeight = 16.sp,
      modifier =
          Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 2.dp, bottom = 9.dp),
  )
}

/** 监视采集方式确认弹窗里的对比表：三列矩阵，事项列窄、两侧值列宽，行间用分组分隔线。 */
@Composable
private fun MonitorBackendCompareTable() {
  val rows =
      listOf(
          Triple("内存占用", "占用偏大，随目录增长", "固定，占用小"),
          Triple("覆盖范围", "✓", "✓"),
          Triple("归因", "✓", "✓"),
          Triple("rename 记录", "拆成两条", "一条带新旧路径 ✓"),
          Triple("持续写入", "一条记录", "多条记录"),
          Triple("内核要求", "无", "需 kprobe（不支持会自动回退）"),
      )
  Column(Modifier.fillMaxWidth()) {
    MonitorBackendCompareRow("事项", "inotify", "eBPF", header = true)
    ConfigDivider()
    rows.forEachIndexed { index, (item, inotify, ebpf) ->
      MonitorBackendCompareRow(item, inotify, ebpf)
      if (index != rows.lastIndex) ConfigDivider()
    }
  }
}

@Composable
private fun MonitorBackendCompareRow(
    item: String,
    inotify: String,
    ebpf: String,
    header: Boolean = false,
) {
  val weight = if (header) FontWeight.Bold else FontWeight.Normal
  val color =
      if (header) MiuixTheme.colorScheme.onSurface
      else MiuixTheme.colorScheme.onSurfaceVariantSummary
  Row(
      modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
      verticalAlignment = Alignment.Top,
  ) {
    Text(
        item,
        modifier = Modifier.weight(1f),
        color = color,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = weight,
    )
    Text(
        inotify,
        modifier = Modifier.weight(1.35f),
        color = color,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = weight,
    )
    Text(
        ebpf,
        modifier = Modifier.weight(1.5f),
        color = color,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = weight,
    )
  }
}
