package org.srx.manager.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "srx_manager")
private const val SharedPrefsName = "srx_manager"
private const val PredictiveBackPrefsKey = "predictive_back"

// 预测式返回需要在 Application.onCreate 里同步取值（那时协程还没法用，DataStore 是
// 异步的），因此另外用 SharedPreferences 存一份。这里把它缓存在内存中：uiPreferences
// 流在 Dispatchers.Main.immediate 上被收集，若每次发射都去 getSharedPreferences 读，
// 就等于在主线程做磁盘 IO，首次访问还要解析 XML。
@Volatile private var predictiveBackCache: Boolean? = null

enum class UiThemeMode {
  Light,
  Dark,
  System,
}

/**
 * 色彩风格 / 色彩标准直接复用官方的枚举，不再自己维护一份： 官方 [top.yukonga.miuix.kmp.theme.ThemePaletteStyle] 有 10 档（含 Cmf），
 * 自建枚举少一档且映射表容易和官方脱节。
 */
typealias UiColorStyle = top.yukonga.miuix.kmp.theme.ThemePaletteStyle

typealias UiColorSpec = top.yukonga.miuix.kmp.theme.ThemeColorSpec

/**
 * 支持 Spec2025 的色彩风格（官方示例 `ThemeSettingsPage` 的同名单）。
 *
 * 其余风格（含 Cmf）只有 Spec2021 可选，所以「风格 + 标准」的无效组合必须收敛， 否则界面显示 2021、实际传给 `ThemeController` 的却是 2025。
 */
private val Spec2025PaletteStyles =
    setOf(
        UiColorStyle.TonalSpot,
        UiColorStyle.Neutral,
        UiColorStyle.Vibrant,
        UiColorStyle.Expressive,
    )

internal fun UiColorStyle.supportsSpec2025(): Boolean = this in Spec2025PaletteStyles

/** 实际生效的色彩标准：风格不支持 2025 时一律回落 2021，界面上就不该再出现无效组合。 */
internal fun effectiveColorSpec(style: UiColorStyle, spec: UiColorSpec): UiColorSpec =
    if (spec == UiColorSpec.Spec2025 && !style.supportsSpec2025()) UiColorSpec.Spec2021 else spec

/**
 * 由旧版两个开关推导三档底栏样式。读取（DataStore 缺键）与还原（老备份没有 `bottom_bar_style`）共用这一份， 避免两处规则各自漂移。
 *
 * 缺省（参数为 null）按旧版的默认值 true 处理：悬浮 + 液态 → 液态胶囊。
 */
private fun deriveBottomBarStyle(
    floatingBottomBar: Boolean?,
    liquidGlass: Boolean?,
): BottomBarStyle =
    when {
      floatingBottomBar == false -> BottomBarStyle.Standard
      liquidGlass != false -> BottomBarStyle.Liquid
      else -> BottomBarStyle.Glass
    }

/** 按名字解析枚举；取值来自 DataStore 或备份文件，可能是旧版本/未知档位，解析不了就当没设过。 */
private inline fun <reified T : Enum<T>> parseEnumName(value: String): T? =
    runCatching { enumValueOf<T>(value) }.getOrNull()

enum class UiThemeStyle {
  Miuix,
  Coui,
}

/**
 * 底栏样式：三种实现并存，由用户在设置里切换。
 * - [Standard]：经典贴边底栏，仅选中项显示文字（HyperOS 4 风格）。
 * - [Glass]：官方 `GlassNavigationBar`，HyperOS 4 玻璃胶囊。
 * - [Liquid]：自写液态底栏（跟手拖拽 + 透镜折射），官方没有等价物。
 */
enum class BottomBarStyle {
  Standard,
  Glass,
  Liquid,
}

/**
 * 顶栏模糊样式，直接对应官方 `GlassTopAppBar(progressiveBlur)`：
 * - [Blur]：整条顶栏统一模糊。
 * - [Progressive]：模糊强度沿竖直方向渐入（随内容滚动折叠）。
 */
enum class TopBarStyle {
  Blur,
  Progressive,
}

data class UiPreferences(
    val bottomBarStyle: BottomBarStyle = BottomBarStyle.Liquid,
    val topBarStyle: TopBarStyle = TopBarStyle.Progressive,
    val liquidGlass: Boolean = true,
    /**
     * 是否启用背景模糊（官方示例的 "Enable Blur Effect"）。
     *
     * 关闭后各页面不再录制 backdrop，顶栏 / 底栏 / 弹窗全部回落到不透明表面， 等价于官方 `rememberBlurBackdrop()` 返回 null 的那条路径。
     */
    val blurEffect: Boolean = true,
    val dynamicColor: Boolean = false,
    // 默认强调色取 Eta 的蓝（0xFF3482FF），与参考项目一致；0 仍表示"跟随系统取色"。
    val accentColor: Int = 0xFF3482FF.toInt(),
    val colorStyle: UiColorStyle = UiColorStyle.TonalSpot,
    // 默认值必须和 [uiPreferences] 读取侧的缺省值一致（Spec2025）：这里是首帧的占位值，
    // 两边不一致时冷启动会先用 2021 画一帧、读到 DataStore 后再跳到 2025，表现为闪一下颜色。
    val colorSpec: UiColorSpec = UiColorSpec.Spec2025,
    val themeMode: UiThemeMode = UiThemeMode.System,
    val themeStyle: UiThemeStyle = UiThemeStyle.Miuix,
    val predictiveBack: Boolean = false,
    val swipeBackGesture: Boolean = true,
    val pageSwipeGesture: Boolean = true,
    val pageScale: Float = 1.0f,
    val autoCheckUpdates: Boolean = true,
    val updateChannel: UpdateChannel = UpdateChannel.Stable,
    /** 文件监视页按应用聚合展示；false 为逐条明细。 */
    val logsGroupedByApp: Boolean = false,
    /**
     * 文件监视页「完整逐条」视图；false 为会话合并视图。与 [logsGroupedByApp] 组成三态 （按应用 / 合并 /
     * 逐条），持久保存：切页不再丢，默认逐条（2026-12-06 用户拍板）。
     */
    val logsShowRawEntries: Boolean = true,
)

class PreferencesRepository(private val context: Context) {
  companion object {
    private const val PageScaleMin = 0.8f
    private const val PageScaleMax = 1.1f

    /**
     * 记录 Application.onCreate 已经同步读到的兼容开关值。
     *
     * 启动时那次读取无法避免（此时协程尚不可用，而 DataStore 是异步的），但把结果 登记进缓存后，后续 uiPreferences 的每次发射都不必再回到磁盘。
     */
    fun seedPredictiveBackCache(enabled: Boolean) {
      predictiveBackCache = enabled
    }
  }

  private val bottomBarStyleKey = stringPreferencesKey("bottom_bar_style")
  private val topBarStyleKey = stringPreferencesKey("top_bar_style")

  // 只读的历史键：旧版本用它俩表达「悬浮底栏 / 液态玻璃」，现在只在 bottomBarStyle 缺省时推导一次，
  // 不再写入（写入口已随三档样式上线删除），保留是为了老用户升级后形态不突变。
  private val floatingBottomBarKey = booleanPreferencesKey("floating_bottom_bar")
  private val liquidGlassKey = booleanPreferencesKey("liquid_glass")
  private val blurEffectKey = booleanPreferencesKey("blur_effect")
  private val dynamicColorKey = booleanPreferencesKey("dynamic_color")
  private val accentColorKey = intPreferencesKey("accent_color")
  private val colorStyleKey = stringPreferencesKey("color_style")
  private val colorSpecKey = stringPreferencesKey("color_spec")
  private val themeModeKey = stringPreferencesKey("theme_mode")
  private val themeStyleKey = stringPreferencesKey("theme_style")
  private val predictiveBackKey = booleanPreferencesKey("predictive_back")
  private val swipeBackGestureKey = booleanPreferencesKey("swipe_back_gesture")
  private val pageSwipeGestureKey = booleanPreferencesKey("page_swipe_gesture")
  private val pageScaleKey = floatPreferencesKey("page_scale")
  private val autoCheckUpdatesKey = booleanPreferencesKey("auto_check_updates")
  private val updateChannelKey = stringPreferencesKey("update_channel")
  private val logsGroupedByAppKey = booleanPreferencesKey("logs_grouped_by_app")
  private val logsShowRawEntriesKey = booleanPreferencesKey("logs_show_raw_entries")

  val uiPreferences: Flow<UiPreferences> =
      context.dataStore.data.map { prefs ->
        UiPreferences(
            // 旧版本只有「悬浮底栏 + 液态玻璃」两个开关，首次读取时按它们推导一次样式。
            bottomBarStyle =
                prefs[bottomBarStyleKey]?.let { parseEnumName<BottomBarStyle>(it) }
                    ?: deriveBottomBarStyle(
                        prefs[floatingBottomBarKey],
                        prefs[liquidGlassKey],
                    ),
            topBarStyle =
                prefs[topBarStyleKey]?.let { parseEnumName<TopBarStyle>(it) }
                    ?: TopBarStyle.Progressive,
            liquidGlass = prefs[liquidGlassKey] ?: true,
            blurEffect = prefs[blurEffectKey] ?: true,
            dynamicColor = prefs[dynamicColorKey] ?: false,
            accentColor = prefs[accentColorKey] ?: 0xFF3482FF.toInt(),
            colorStyle =
                prefs[colorStyleKey]?.let { parseEnumName<UiColorStyle>(it) }
                    ?: UiColorStyle.TonalSpot,
            colorSpec =
                prefs[colorSpecKey]?.let { parseEnumName<UiColorSpec>(it) } ?: UiColorSpec.Spec2025,
            themeMode =
                prefs[themeModeKey]?.let { parseEnumName<UiThemeMode>(it) } ?: UiThemeMode.System,
            themeStyle =
                prefs[themeStyleKey]?.let { parseEnumName<UiThemeStyle>(it) } ?: UiThemeStyle.Miuix,
            predictiveBack = predictiveBackCompatPref(),
            swipeBackGesture = prefs[swipeBackGestureKey] ?: true,
            pageSwipeGesture = prefs[pageSwipeGestureKey] ?: true,
            pageScale = normalizePageScale(prefs[pageScaleKey]),
            autoCheckUpdates = prefs[autoCheckUpdatesKey] ?: true,
            updateChannel =
                prefs[updateChannelKey]?.let { parseEnumName<UpdateChannel>(it) }
                    ?: UpdateChannel.Stable,
            logsGroupedByApp = prefs[logsGroupedByAppKey] ?: false,
            logsShowRawEntries = prefs[logsShowRawEntriesKey] ?: true,
        )
      }

  suspend fun setLogsGroupedByApp(enabled: Boolean) {
    context.dataStore.edit { it[logsGroupedByAppKey] = enabled }
  }

  suspend fun setLogsShowRawEntries(enabled: Boolean) {
    context.dataStore.edit { it[logsShowRawEntriesKey] = enabled }
  }

  suspend fun setBottomBarStyle(style: BottomBarStyle) {
    context.dataStore.edit { it[bottomBarStyleKey] = style.name }
  }

  suspend fun setTopBarStyle(style: TopBarStyle) {
    context.dataStore.edit { it[topBarStyleKey] = style.name }
  }

  suspend fun setBlurEffect(enabled: Boolean) {
    context.dataStore.edit { it[blurEffectKey] = enabled }
  }

  suspend fun setDynamicColor(enabled: Boolean) {
    context.dataStore.edit { it[dynamicColorKey] = enabled }
  }

  suspend fun setAccentColor(color: Int) {
    context.dataStore.edit { it[accentColorKey] = color }
  }

  suspend fun setColorStyle(style: UiColorStyle) {
    context.dataStore.edit { it[colorStyleKey] = style.name }
  }

  suspend fun setColorSpec(spec: UiColorSpec) {
    context.dataStore.edit { it[colorSpecKey] = spec.name }
  }

  suspend fun setThemeMode(mode: UiThemeMode) {
    context.dataStore.edit { it[themeModeKey] = mode.name }
  }

  suspend fun setThemeStyle(style: UiThemeStyle) {
    context.dataStore.edit { it[themeStyleKey] = style.name }
  }

  suspend fun setPredictiveBack(enabled: Boolean, persistCompatPref: Boolean = true) {
    if (persistCompatPref) setPredictiveBackCompatPref(enabled)
    context.dataStore.edit { it[predictiveBackKey] = enabled }
  }

  suspend fun setSwipeBackGesture(enabled: Boolean) {
    context.dataStore.edit { it[swipeBackGestureKey] = enabled }
  }

  suspend fun setPageSwipeGesture(enabled: Boolean) {
    context.dataStore.edit { it[pageSwipeGestureKey] = enabled }
  }

  suspend fun setPageScale(scale: Float) {
    context.dataStore.edit { it[pageScaleKey] = normalizePageScale(scale) }
  }

  suspend fun setAutoCheckUpdates(enabled: Boolean) {
    context.dataStore.edit { it[autoCheckUpdatesKey] = enabled }
  }

  suspend fun setUpdateChannel(channel: UpdateChannel) {
    context.dataStore.edit { it[updateChannelKey] = channel.name }
  }

  suspend fun readBackupUiPreferences(): BackupUiPreferences {
    val prefs = uiPreferences.first()
    return BackupUiPreferences(
        predictiveBack = prefs.predictiveBack,
        swipeBackGesture = prefs.swipeBackGesture,
        pageSwipeGesture = prefs.pageSwipeGesture,
        // 旧版的这两个开关已经从界面移除，导出时按当前三档样式投影一次：
        // 新备份还原到旧版 App 时形态才对得上（旧版只认这两个布尔值）。
        floatingBottomBar = prefs.bottomBarStyle != BottomBarStyle.Standard,
        liquidGlass = prefs.bottomBarStyle == BottomBarStyle.Liquid,
        blurEffect = prefs.blurEffect,
        bottomBarStyle = prefs.bottomBarStyle.name,
        topBarStyle = prefs.topBarStyle.name,
        dynamicColor = prefs.dynamicColor,
        accentColor = prefs.accentColor,
        colorStyle = prefs.colorStyle.name,
        colorSpec = prefs.colorSpec.name,
        themeMode = prefs.themeMode.name,
        themeStyle = prefs.themeStyle.name,
        pageScale = prefs.pageScale,
        logsGroupedByApp = prefs.logsGroupedByApp,
        logsShowRawEntries = prefs.logsShowRawEntries,
        autoCheckUpdates = prefs.autoCheckUpdates,
        updateChannel = prefs.updateChannel.name,
    )
  }

  suspend fun restoreBackupUiPreferences(preferences: BackupUiPreferences) {
    preferences.predictiveBack?.let { setPredictiveBack(it) }
    context.dataStore.edit {
      preferences.swipeBackGesture?.let { value -> it[swipeBackGestureKey] = value }
      preferences.pageSwipeGesture?.let { value -> it[pageSwipeGestureKey] = value }
      preferences.floatingBottomBar?.let { value -> it[floatingBottomBarKey] = value }
      // 老备份只有"悬浮底栏/液态玻璃"两个开关，没有三档样式：还原时按同一套规则推导一次，
      // 否则用户从旧备份恢复后底栏会跳到默认的液态样式。
      if (
          preferences.bottomBarStyle == null &&
              (preferences.floatingBottomBar != null || preferences.liquidGlass != null)
      ) {
        it[bottomBarStyleKey] =
            deriveBottomBarStyle(preferences.floatingBottomBar, preferences.liquidGlass).name
      }
      preferences.bottomBarStyle?.let { name ->
        parseEnumName<BottomBarStyle>(name)?.let { style -> it[bottomBarStyleKey] = style.name }
      }
      preferences.topBarStyle?.let { name ->
        parseEnumName<TopBarStyle>(name)?.let { style -> it[topBarStyleKey] = style.name }
      }
      preferences.liquidGlass?.let { value -> it[liquidGlassKey] = value }
      preferences.blurEffect?.let { value -> it[blurEffectKey] = value }
      preferences.dynamicColor?.let { value -> it[dynamicColorKey] = value }
      preferences.accentColor?.let { value -> it[accentColorKey] = value }
      preferences.colorStyle?.let { name ->
        parseEnumName<UiColorStyle>(name)?.let { style -> it[colorStyleKey] = style.name }
      }
      preferences.colorSpec?.let { name ->
        parseEnumName<UiColorSpec>(name)?.let { spec -> it[colorSpecKey] = spec.name }
      }
      preferences.themeMode?.let { name ->
        parseEnumName<UiThemeMode>(name)?.let { mode -> it[themeModeKey] = mode.name }
      }
      preferences.themeStyle?.let { name ->
        parseEnumName<UiThemeStyle>(name)?.let { style -> it[themeStyleKey] = style.name }
      }
      preferences.pageScale?.let { value -> it[pageScaleKey] = normalizePageScale(value) }
      preferences.logsGroupedByApp?.let { value -> it[logsGroupedByAppKey] = value }
      preferences.logsShowRawEntries?.let { value -> it[logsShowRawEntriesKey] = value }
      preferences.autoCheckUpdates?.let { value -> it[autoCheckUpdatesKey] = value }
      preferences.updateChannel?.let { name ->
        parseEnumName<UpdateChannel>(name)?.let { channel -> it[updateChannelKey] = channel.name }
      }
    }
  }

  /**
   * 写入预测式返回的兼容开关。
   *
   * 用 apply 异步落盘：调用方紧接着会 recreate Activity，而重建后的读取走内存缓存， 不依赖这次写盘是否已完成；进程被杀时 apply 同样会保证落盘。
   */
  fun setPredictiveBackCompatPref(enabled: Boolean) {
    predictiveBackCache = enabled
    context
        .getSharedPreferences(SharedPrefsName, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(PredictiveBackPrefsKey, enabled)
        .apply()
  }

  private fun predictiveBackCompatPref(): Boolean =
      predictiveBackCache
          ?: context
              .getSharedPreferences(SharedPrefsName, Context.MODE_PRIVATE)
              .getBoolean(PredictiveBackPrefsKey, false)
              .also { predictiveBackCache = it }

  private fun normalizePageScale(scale: Float?): Float {
    val value = scale ?: 1.0f
    return if (value.isFinite()) value.coerceIn(PageScaleMin, PageScaleMax) else 1.0f
  }
}
