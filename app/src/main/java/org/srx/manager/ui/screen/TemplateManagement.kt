package org.srx.manager.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.shape.CouiShape
import org.srx.manager.CenteredDialog
import org.srx.manager.GlassCard
import org.srx.manager.RoundIconAction
import org.srx.manager.SrxDialogButton
import org.srx.manager.SrxDialogButtonRole
import org.srx.manager.SrxTextField
import org.srx.manager.data.AppConfig
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.SrxConfigNormalizer
import org.srx.manager.data.UserProfile
import org.srx.manager.rememberSrxLazyListOverscrollEffect
import org.srx.manager.ui.coui.CouiSettingRow
import org.srx.manager.ui.coui.couiCardFill
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.SrxShapes
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
internal fun TemplateManageRow(
    template: ConfigTemplate,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
  if (isSrxThemeCoui()) {
    // 与同屏其它设置行共用 ItemTitle 16sp / ItemSummary 13sp / 24dp 图标槽位，
    // 不再出现标题落成 13sp 摘要、图标缩成 19dp 的层级和尺寸偏差。
    CouiSettingRow(
        title = template.name,
        summary = "${template.config.users.size} 个用户配置",
        leading = { SettingsRowIcon(SrxIcon.Tune) },
        trailing = {
          RoundIconAction(
              icon = SrxIcon.Delete,
              contentDescription = "删除模板",
              onClick = onDelete,
              danger = true,
              size = 34.dp,
              iconSize = 16.dp,
          )
        },
        onClick = onEdit,
    )
    return
  }
  Row(
      modifier =
          Modifier.fillMaxWidth()
              .clickable(onClick = onEdit)
              .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    SrxThemeIcon(
        icon = SrxIcon.Tune,
        contentDescription = null,
        tint = MiuixTheme.colorScheme.primary,
        modifier = Modifier.size(19.dp),
    )
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
          template.name,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      Text(
          "${template.config.users.size} 个用户配置",
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          fontSize = 11.sp,
      )
    }
    RoundIconAction(
        SrxIcon.Delete,
        "删除模板",
        onDelete,
        danger = true,
        size = 34.dp,
        iconSize = 16.dp,
    )
  }
}

@Composable
internal fun TemplateEditorDialog(
    template: ConfigTemplate,
    userId: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onSave: (ConfigTemplate) -> Unit,
) {
  // 两个主题的 TextField 都直接接收 String；COUI 新版的 String 重载由内部维护选区，
  // 不再像旧实现那样每次重组新建 TextFieldValue 把光标打回行首。
  var nameField by remember(template.id) { mutableStateOf(template.name) }
  var profile by
      remember(template.id, userId) {
        mutableStateOf(template.config.users[userId] ?: DisabledDefaultProfile)
      }
  var readOnlyEditorEnabled by
      remember(template.id, userId) { mutableStateOf(profile.readOnlyPaths.isNotEmpty()) }
  LaunchedEffect(profile.readOnlyPaths) {
    if (profile.readOnlyPaths.isNotEmpty()) {
      readOnlyEditorEnabled = true
    }
  }
  fun updateProfile(transform: (UserProfile) -> UserProfile) {
    profile = transform(profile)
  }
  val coui = isSrxThemeCoui()
  val screenHeightDp = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
  // COUI 弹窗卡片上限 632dp，标题与操作栏各占一段；列表按剩余空间取上限，
  // 避免列表总高超过卡片后把标题区一起拖进滚动区。Miuix 仍按屏幕比例限高。
  val listMaxHeight =
      if (coui) (screenHeightDp * 0.48f).dp.coerceIn(240.dp, 440.dp)
      else (screenHeightDp * 0.56f).dp
  val listOverscrollEffect = rememberSrxLazyListOverscrollEffect()

  CenteredDialog(
      show = true,
      // COUI 使用固定标题槽；Miuix 继续保留列表上方带应用图标感的标题栏与关闭按钮。
      title = if (coui) "编辑模板" else null,
      // 之前写死 720dp：比手机屏幕还高，弹窗底部被裁掉，底部的取消/保存看起来
      // 就成了"高度不对"。改为按屏幕高度取上限。
      modifier = Modifier.heightIn(max = (screenHeightDp * 0.88f).dp),
      maxWidth = 680.dp,
      outsideMargin = DpSize(16.dp, 16.dp),
      insideMargin = if (coui) DpSize(24.dp, 0.dp) else DpSize.Zero,
      onDismiss = onDismiss,
      actions =
          listOf(
              SrxDialogButton("取消", onDismiss),
              SrxDialogButton(
                  "保存",
                  {
                    val cleanName = nameField.trim()
                    if (cleanName.isNotBlank()) {
                      onSave(
                          template.copy(
                              name = cleanName,
                              config =
                                  AppConfig(users = template.config.users + (userId to profile)),
                          )
                      )
                    }
                  },
                  SrxDialogButtonRole.Primary,
              ),
          ),
  ) {
    Column(Modifier.fillMaxWidth()) {
      if (!coui) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
              "编辑模板",
              color = org.srx.manager.ui.theme.srxPrimaryTextColor(),
              modifier = Modifier.weight(1f),
              fontSize = 18.sp,
              fontWeight = FontWeight.Black,
          )
          RoundIconAction(
              SrxIcon.Close,
              "关闭",
              onDismiss,
              size = 36.dp,
              iconSize = 18.dp,
          )
        }
      }
      LazyColumn(
          // 限制列表最大高度，底部操作由 CenteredDialog 固定在面板内，避免被长列表挤出可视区域。
          modifier =
              Modifier.fillMaxWidth()
                  .heightIn(max = listMaxHeight)
                  .then(if (coui) Modifier else Modifier.overScrollVertical()),
          // COUI 的居中列已负责 24dp 内容边距，这里不再叠加第二层水平缩进。
          contentPadding =
              if (coui) PaddingValues(0.dp) else PaddingValues(horizontal = 16.dp, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(SrxRowMetrics.groupSpacing()),
          overscrollEffect = listOverscrollEffect,
      ) {
        item {
          if (isSrxThemeCoui()) {
            // COUI 输入框本身不画卡片底；独立使用时按官方文档挂在 CouiShape 卡片面上。
            val shape = CouiShape(SrxShapes.card, 3f)
            Box(modifier = Modifier.fillMaxWidth().clip(shape).background(couiCardFill(), shape)) {
              com.itos.coui.textfield.TextField(
                  modifier = Modifier.fillMaxWidth(),
                  value = nameField,
                  onValueChange = { next -> if (next.length <= 48) nameField = next },
                  title = "模板名称",
                  placeholder = "请输入模板名称",
              )
            }
          } else {
            SrxTextField(
                value = nameField,
                onValueChange = { next -> if (next.length <= 48) nameField = next },
                label = "模板名称",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
          }
        }
        item {
          // 用项目自己的 GlassCard：它会按「是否在弹窗内」把卡片色提亮/压暗一档，
          // Miuix 的 GlassCard 是半透明白，浅色弹窗面板本身是白的，卡片就完全看不见了。
          GlassCard(
              cornerRadius = SrxShapes.inner,
              insideMargin = PaddingValues(0.dp),
          ) {
            CompactSwitchRow(
                title = "启用重定向",
                icon = SrxIcon.Update,
                checked = profile.enabled,
                onCheckedChange = { checked -> updateProfile { it.copy(enabled = checked) } },
            )
            CompactSwitchRow(
                title = "仅映射模式",
                icon = SrxIcon.Tune,
                checked = profile.mappingModeOnly,
                onCheckedChange = { checked ->
                  updateProfile { it.copy(mappingModeOnly = checked) }
                },
            )
            CompactSwitchRow(
                title = "只读模式",
                icon = SrxIcon.Lock,
                checked = readOnlyEditorEnabled || profile.readOnlyPaths.isNotEmpty(),
                onCheckedChange = { checked ->
                  readOnlyEditorEnabled = checked
                  if (!checked) {
                    updateProfile { it.copy(readOnlyPaths = emptyList()) }
                  }
                },
                showDivider = false,
            )
          }
        }
        item {
          PathEditorCard(
              title = "允许路径",
              emptyHint = "允许路径可直接访问；仅支持共享存储根下的相对路径；! 可排除子路径，* 和 ? 在默认方案下会退化匹配",
              values = profile.allowedRealPaths,
              addLabel = "添加允许路径",
              placeholder = "路径",
              userId = userId,
              onListDirectories = onListDirectories,
              onAdd = { value ->
                updateProfile {
                  it.copy(
                      allowedRealPaths =
                          (it.allowedRealPaths + normalizeEditablePathInput(value, userId, true))
                              .filter(String::isNotBlank)
                              .distinct()
                              .sorted(),
                  )
                }
              },
              onUpdate = { old, value ->
                updateProfile {
                  val path = normalizeEditablePathInput(value, userId, true)
                  it.copy(
                      allowedRealPaths =
                          (it.allowedRealPaths - old + path)
                              .filter(String::isNotBlank)
                              .distinct()
                              .sorted(),
                  )
                }
              },
              onRemove = { value ->
                updateProfile { it.copy(allowedRealPaths = it.allowedRealPaths - value) }
              },
              allowRuleSyntax = true,
              boundaryHint = "边界：填写共享存储根下的相对路径，例如 Download/MyApp。",
          )
        }
        if (readOnlyEditorEnabled || profile.readOnlyPaths.isNotEmpty()) {
          item {
            PathEditorCard(
                title = "只读路径",
                emptyHint = "只读路径保持可读但禁止写入；仅支持共享存储根下的相对路径；可用 ! 排除子路径，默认方案会退化通配",
                values = profile.readOnlyPaths,
                addLabel = "添加只读路径",
                placeholder = "路径或通配符",
                userId = userId,
                onListDirectories = onListDirectories,
                onAdd = { value ->
                  updateProfile {
                    val path =
                        SrxConfigNormalizer.sanitizeEditablePath(
                            normalizeEditablePathInput(value, userId, true),
                            allowRuleSyntax = true,
                            allowWildcards = true,
                        )
                    it.copy(
                        readOnlyPaths =
                            (it.readOnlyPaths + path)
                                .filter(String::isNotBlank)
                                .distinct()
                                .sorted(),
                    )
                  }
                },
                onUpdate = { old, value ->
                  updateProfile {
                    val path =
                        SrxConfigNormalizer.sanitizeEditablePath(
                            normalizeEditablePathInput(value, userId, true),
                            allowRuleSyntax = true,
                            allowWildcards = true,
                        )
                    it.copy(
                        readOnlyPaths =
                            (it.readOnlyPaths - old + path)
                                .filter(String::isNotBlank)
                                .distinct()
                                .sorted(),
                    )
                  }
                },
                onRemove = { value ->
                  updateProfile { it.copy(readOnlyPaths = it.readOnlyPaths - value) }
                },
                allowRuleSyntax = true,
                allowWildcards = true,
                boundaryHint = "边界：填写共享存储根下的相对路径，例如 Pictures/Original；可用 *、? 及 ! 排除子路径。",
            )
          }
        }
        if (profile.mappingModeOnly) {
          item {
            PathEditorCard(
                title = "沙盒路径",
                emptyHint = "仅映射模式下，未命中映射且匹配沙盒路径时将进入应用沙盒；支持 *、? 通配及 ! 排除子路径",
                values = profile.sandboxedPaths,
                addLabel = "添加沙盒路径",
                placeholder = "路径",
                userId = userId,
                onListDirectories = onListDirectories,
                onAdd = { value ->
                  updateProfile {
                    it.copy(
                        sandboxedPaths =
                            (it.sandboxedPaths + normalizeEditablePathInput(value, userId, true))
                                .filter(String::isNotBlank)
                                .distinct()
                                .sorted(),
                    )
                  }
                },
                onUpdate = { old, value ->
                  updateProfile {
                    it.copy(
                        sandboxedPaths =
                            (it.sandboxedPaths - old +
                                    normalizeEditablePathInput(value, userId, true))
                                .filter(String::isNotBlank)
                                .distinct()
                                .sorted(),
                    )
                  }
                },
                onRemove = { value ->
                  updateProfile { it.copy(sandboxedPaths = it.sandboxedPaths - value) }
                },
                allowRuleSyntax = true,
                allowWildcards = true,
                boundaryHint = "边界：填写共享存储根下的相对路径；支持 *、? 通配及 ! 排除子路径。",
            )
          }
        }
        item {
          MappingEditorCard(
              mappings = profile.pathMappings,
              userId = userId,
              // 模板不属于某个具体应用，拼不出私有目录：传空串，按钮不显示。
              packageName = "",
              onListDirectories = onListDirectories,
              onAdd = { from, to ->
                val cleanFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(from, true)
                val cleanTo = SrxConfigNormalizer.sanitizeEditableMappingPath(to, false)
                if (cleanFrom.isNotBlank() && cleanTo.isNotBlank() && cleanFrom != cleanTo) {
                  updateProfile {
                    it.copy(pathMappings = (it.pathMappings + (cleanFrom to cleanTo)).toSortedMap())
                  }
                }
              },
              onUpdate = { old, from, to ->
                val cleanOldFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(old, true)
                val cleanFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(from, true)
                val cleanTo = SrxConfigNormalizer.sanitizeEditableMappingPath(to, false)
                if (cleanFrom.isNotBlank() && cleanTo.isNotBlank() && cleanFrom != cleanTo) {
                  updateProfile {
                    val mappings = it.pathMappings.toMutableMap()
                    mappings.remove(old)
                    mappings.remove(cleanOldFrom)
                    mappings[cleanFrom] = cleanTo
                    it.copy(pathMappings = mappings.toSortedMap())
                  }
                }
              },
              onRemove = { from ->
                updateProfile { it.copy(pathMappings = it.pathMappings - from) }
              },
          )
        }
      }
    }
  }
}
