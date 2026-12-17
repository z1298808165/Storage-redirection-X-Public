package org.srx.manager.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import com.itos.coui.icon.Icon as CouiIcon
import com.itos.coui.icons.CouiIcons
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Background
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Contacts
import top.yukonga.miuix.kmp.icon.symbol.CopyEditPoint
import top.yukonga.miuix.kmp.icon.symbol.Cycle
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.FitToScreen
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.IcSplitScreenHorizontal
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.LeftSplitScreen1
import top.yukonga.miuix.kmp.icon.symbol.LeftSplitScreen2
import top.yukonga.miuix.kmp.icon.symbol.ListView
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.MultiScreen
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.PadDevice
import top.yukonga.miuix.kmp.icon.symbol.PaperTexture
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Security2
import top.yukonga.miuix.kmp.icon.symbol.SelectAll
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Stylus
import top.yukonga.miuix.kmp.icon.symbol.SwapSmallWindows
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.ToggleControlShortcut
import top.yukonga.miuix.kmp.icon.symbol.TopNavigation
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.icon.symbol.Update
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * 全项目图标的语义标识。
 *
 * 调用方只表达「要什么动作」，具体图形由当前主题决定：
 * - Miuix 使用 HyperOS Symbols（可变字重静态化）；
 * - COUI 使用 COUI-Kit 预置图标，库中未覆盖的通用图形按 COUI 的圆角线性/实心语言补齐。
 */
enum class SrxIcon {
  Grid,
  List,
  Notes,
  Settings,
  Ok,
  Close,
  BackChevron,
  ChevronForward,
  ExpandMore,
  Popup,
  Add,
  Delete,
  Tune,
  SelectAll,
  Refresh,
  Update,
  Download,
  Import,
  File,
  Info,
  Lock,
  Search,
  Folder,
  Security2,
  ToggleControlShortcut,
  Widget,
  Background,
  PaperTexture,
  PadDevice,
  SwapSmallWindows,
  FitToScreen,
  MultiScreen,
  User,
  Cycle,
  CopyEdit,
  SplitScreenHorizontal,
  Stylus,
  Tags,
  TopNavigation,
  LeftSplitScreen1,
  LeftSplitScreen2,
}

@Composable
internal fun srxIconVector(icon: SrxIcon): ImageVector =
    if (isSrxThemeCoui()) couiIconVector(icon) else MiuixIconSet.vector(icon)

@Composable
internal fun srxNavigationIconVector(icon: SrxIcon, selected: Boolean): ImageVector =
    if (!isSrxThemeCoui()) {
      MiuixIconSet.vector(icon)
    } else {
      when (icon) {
        SrxIcon.Grid -> if (selected) CouiIcons.Filled.Grid else CouiFallbackIcons.GridOutline
        SrxIcon.List ->
            if (selected) CouiFallbackIcons.ListFilled else CouiFallbackIcons.ListOutline
        SrxIcon.Notes ->
            if (selected) CouiFallbackIcons.LogsFilled else CouiFallbackIcons.LogsOutline
        SrxIcon.Settings -> if (selected) CouiIcons.Filled.Setting else CouiIcons.Outlined.Setting
        else -> couiIconVector(icon)
      }
    }

/** 按当前主题选择图形与官方 Icon 组件，避免在 COUI 页面里混用 Miuix Symbol。 */
@Composable
internal fun SrxThemeIcon(
    icon: SrxIcon,
    contentDescription: String?,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    tint: Color? = null,
) {
  val vector = srxIconVector(icon)
  if (isSrxThemeCoui()) {
    if (tint == null) {
      CouiIcon(
          modifier = modifier,
          imageVector = vector,
          contentDescription = contentDescription,
      )
    } else {
      CouiIcon(
          modifier = modifier,
          imageVector = vector,
          contentDescription = contentDescription,
          tint = tint,
      )
    }
  } else {
    if (tint == null) {
      MiuixIcon(imageVector = vector, contentDescription = contentDescription, modifier = modifier)
    } else {
      MiuixIcon(
          imageVector = vector,
          contentDescription = contentDescription,
          modifier = modifier,
          tint = tint,
      )
    }
  }
}

@Composable
private fun couiIconVector(icon: SrxIcon): ImageVector =
    when (icon) {
      SrxIcon.Grid -> CouiIcons.Filled.Grid
      SrxIcon.List -> CouiFallbackIcons.ListFilled
      SrxIcon.Notes -> CouiFallbackIcons.LogsFilled
      SrxIcon.Settings -> CouiIcons.Filled.Setting
      SrxIcon.Ok -> CouiFallbackIcons.Check
      SrxIcon.Close -> CouiIcons.Filled.Close
      SrxIcon.BackChevron -> CouiIcons.Filled.Back
      SrxIcon.ChevronForward -> CouiIcons.Filled.Next
      SrxIcon.ExpandMore -> CouiFallbackIcons.ChevronDown
      SrxIcon.Popup -> CouiIcons.Outlined.Popup
      SrxIcon.Add -> CouiIcons.Filled.Add
      SrxIcon.Delete -> CouiIcons.Filled.Delete
      SrxIcon.Tune -> CouiIcons.Outlined.SliderCustom
      SrxIcon.SelectAll -> CouiFallbackIcons.SelectAll
      SrxIcon.Refresh -> CouiFallbackIcons.Refresh
      SrxIcon.Update -> CouiFallbackIcons.Update
      SrxIcon.Download -> CouiFallbackIcons.Download
      SrxIcon.Import -> CouiFallbackIcons.Import
      SrxIcon.File -> CouiFallbackIcons.File
      SrxIcon.Info -> CouiIcons.Filled.Info
      SrxIcon.Lock -> CouiIcons.Filled.Lock
      SrxIcon.Search -> CouiIcons.Outlined.Search
      SrxIcon.Folder -> CouiFallbackIcons.Folder
      SrxIcon.Security2 -> CouiIcons.Filled.ShieldCheck
      SrxIcon.ToggleControlShortcut -> CouiFallbackIcons.Toggle
      SrxIcon.Widget -> CouiIcons.Filled.Grid
      SrxIcon.Background -> CouiIcons.Filled.Photo
      SrxIcon.PaperTexture -> CouiIcons.Filled.WandSpark
      SrxIcon.PadDevice -> CouiIcons.Filled.Phone
      SrxIcon.SwapSmallWindows -> CouiIcons.Filled.MultiPhone
      SrxIcon.FitToScreen -> CouiIcons.Filled.Scan
      SrxIcon.MultiScreen -> CouiIcons.Outlined.LayoutSpliced
      SrxIcon.User -> CouiIcons.Filled.UserCircle
      SrxIcon.Cycle -> CouiFallbackIcons.Refresh
      SrxIcon.CopyEdit -> CouiIcons.Filled.Pen
      SrxIcon.SplitScreenHorizontal -> CouiIcons.Outlined.LayoutSpliced
      SrxIcon.Stylus -> CouiIcons.Filled.Pen
      SrxIcon.Tags -> CouiFallbackIcons.Tag
      SrxIcon.TopNavigation -> CouiFallbackIcons.TopBar
      SrxIcon.LeftSplitScreen1 -> CouiIcons.Filled.PanelEnterLeft
      SrxIcon.LeftSplitScreen2 -> CouiIcons.Filled.PanelEnterRight
    }

/** Miuix HyperOS Symbols 映射。字重集中在这里，调用点不接触 Symbol API。 */
private object MiuixIconSet {
  private val Weight: Float = SymbolWeights.Regular

  private val grid = MiuixIcons.Symbol.GridView.toImageVector(Weight)
  private val list = MiuixIcons.Symbol.ListView.toImageVector(Weight)
  private val notes = MiuixIcons.Symbol.Notes.toImageVector(Weight)
  private val settings = MiuixIcons.Symbol.Settings.toImageVector(Weight)
  private val ok = MiuixIcons.Symbol.Ok.toImageVector(Weight)
  private val close = MiuixIcons.Symbol.Close1.toImageVector(Weight)
  private val back = MiuixIcons.Symbol.ChevronBackward.toImageVector(Weight)
  private val chevronForward = MiuixIcons.Symbol.ChevronForward.toImageVector(Weight)
  private val expandMore = MiuixIcons.Symbol.ExpandMore1.toImageVector(Weight)
  private val add = MiuixIcons.Symbol.Add.toImageVector(Weight)
  private val delete = MiuixIcons.Symbol.Delete.toImageVector(Weight)
  private val tune = MiuixIcons.Symbol.Tune.toImageVector(Weight)
  private val selectAll = MiuixIcons.Symbol.SelectAll.toImageVector(Weight)
  private val refresh = MiuixIcons.Symbol.Refresh.toImageVector(Weight)
  private val update = MiuixIcons.Symbol.Update.toImageVector(Weight)
  private val download = MiuixIcons.Symbol.Download.toImageVector(Weight)
  private val import = MiuixIcons.Symbol.Import.toImageVector(Weight)
  private val file = MiuixIcons.Symbol.File.toImageVector(Weight)
  private val info = MiuixIcons.Symbol.Info.toImageVector(Weight)
  private val lock = MiuixIcons.Symbol.Lock.toImageVector(Weight)
  private val search = MiuixIcons.Symbol.Search.toImageVector(Weight)
  private val folder = MiuixIcons.Symbol.Folder.toImageVector(Weight)
  private val security = MiuixIcons.Symbol.Security2.toImageVector(Weight)
  private val toggle = MiuixIcons.Symbol.ToggleControlShortcut.toImageVector(Weight)
  private val widget = MiuixIcons.Symbol.Widget.toImageVector(Weight)
  private val background = MiuixIcons.Symbol.Background.toImageVector(Weight)
  private val paper = MiuixIcons.Symbol.PaperTexture.toImageVector(Weight)
  private val pad = MiuixIcons.Symbol.PadDevice.toImageVector(Weight)
  private val swap = MiuixIcons.Symbol.SwapSmallWindows.toImageVector(Weight)
  private val fit = MiuixIcons.Symbol.FitToScreen.toImageVector(Weight)
  private val multi = MiuixIcons.Symbol.MultiScreen.toImageVector(Weight)
  private val user = MiuixIcons.Symbol.Contacts.toImageVector(Weight)
  private val cycle = MiuixIcons.Symbol.Cycle.toImageVector(Weight)
  private val copyEdit = MiuixIcons.Symbol.CopyEditPoint.toImageVector(Weight)
  private val split = MiuixIcons.Symbol.IcSplitScreenHorizontal.toImageVector(Weight)
  private val stylus = MiuixIcons.Symbol.Stylus.toImageVector(Weight)
  private val tags = MiuixIcons.Symbol.Tags.toImageVector(Weight)
  private val topNav = MiuixIcons.Symbol.TopNavigation.toImageVector(Weight)
  private val left1 = MiuixIcons.Symbol.LeftSplitScreen1.toImageVector(Weight)
  private val left2 = MiuixIcons.Symbol.LeftSplitScreen2.toImageVector(Weight)

  fun vector(icon: SrxIcon): ImageVector =
      when (icon) {
        SrxIcon.Grid -> grid
        SrxIcon.List -> list
        SrxIcon.Notes -> notes
        SrxIcon.Settings -> settings
        SrxIcon.Ok -> ok
        SrxIcon.Close -> close
        SrxIcon.BackChevron -> back
        SrxIcon.ChevronForward -> chevronForward
        SrxIcon.ExpandMore -> expandMore
        SrxIcon.Popup -> expandMore
        SrxIcon.Add -> add
        SrxIcon.Delete -> delete
        SrxIcon.Tune -> tune
        SrxIcon.SelectAll -> selectAll
        SrxIcon.Refresh -> refresh
        SrxIcon.Update -> update
        SrxIcon.Download -> download
        SrxIcon.Import -> import
        SrxIcon.File -> file
        SrxIcon.Info -> info
        SrxIcon.Lock -> lock
        SrxIcon.Search -> search
        SrxIcon.Folder -> folder
        SrxIcon.Security2 -> security
        SrxIcon.ToggleControlShortcut -> toggle
        SrxIcon.Widget -> widget
        SrxIcon.Background -> background
        SrxIcon.PaperTexture -> paper
        SrxIcon.PadDevice -> pad
        SrxIcon.SwapSmallWindows -> swap
        SrxIcon.FitToScreen -> fit
        SrxIcon.MultiScreen -> multi
        SrxIcon.User -> user
        SrxIcon.Cycle -> cycle
        SrxIcon.CopyEdit -> copyEdit
        SrxIcon.SplitScreenHorizontal -> split
        SrxIcon.Stylus -> stylus
        SrxIcon.Tags -> tags
        SrxIcon.TopNavigation -> topNav
        SrxIcon.LeftSplitScreen1 -> left1
        SrxIcon.LeftSplitScreen2 -> left2
      }
}

/** COUI-Kit 未收录的通用图形：统一按 24dp 视口、约 18–20dp 可视外框与圆角线条语言补齐。 */
private object CouiFallbackIcons {
  val Check: ImageVector by lazy {
    vector("CouiCheck") {
      stroke(2.2f) {
        moveTo(4f, 12.2f)
        lineTo(9.4f, 17.6f)
        lineTo(20f, 6.4f)
      }
    }
  }

  val ChevronDown: ImageVector by lazy {
    vector("CouiChevronDown") {
      stroke(1.8f) {
        moveTo(6f, 9f)
        lineTo(12f, 15f)
        lineTo(18f, 9f)
      }
    }
  }

  val ListFilled: ImageVector by lazy {
    vector("CouiListFilled") {
      stroke(2.5f) {
        moveTo(4.2f, 5.2f)
        lineTo(4.3f, 5.2f)
        moveTo(8.4f, 5.2f)
        lineTo(20.2f, 5.2f)
        moveTo(4.2f, 12f)
        lineTo(4.3f, 12f)
        moveTo(8.4f, 12f)
        lineTo(20.2f, 12f)
        moveTo(4.2f, 18.8f)
        lineTo(4.3f, 18.8f)
        moveTo(8.4f, 18.8f)
        lineTo(20.2f, 18.8f)
      }
    }
  }

  val ListOutline: ImageVector by lazy {
    vector("CouiListOutline") {
      stroke(1.8f) {
        moveTo(4.4f, 5.2f)
        lineTo(4.5f, 5.2f)
        moveTo(8.4f, 5.2f)
        lineTo(20.2f, 5.2f)
        moveTo(4.4f, 12f)
        lineTo(4.5f, 12f)
        moveTo(8.4f, 12f)
        lineTo(20.2f, 12f)
        moveTo(4.4f, 18.8f)
        lineTo(4.5f, 18.8f)
        moveTo(8.4f, 18.8f)
        lineTo(20.2f, 18.8f)
      }
    }
  }

  val GridOutline: ImageVector by lazy {
    vector("CouiGridOutline") {
      stroke(1.8f) {
        roundRect(3.2f, 3.2f, 7.6f, 7.6f, 1.6f)
        roundRect(13.2f, 3.2f, 7.6f, 7.6f, 1.6f)
        roundRect(3.2f, 13.2f, 7.6f, 7.6f, 1.6f)
        roundRect(13.2f, 13.2f, 7.6f, 7.6f, 1.6f)
      }
    }
  }

  val LogsOutline: ImageVector by lazy {
    vector("CouiLogsOutline") {
      stroke(1.8f) {
        roundRect(3.2f, 3f, 17.6f, 18f, 2.4f)
        moveTo(7f, 8f)
        lineTo(17f, 8f)
        moveTo(7f, 12f)
        lineTo(17f, 12f)
        moveTo(7f, 16f)
        lineTo(13.6f, 16f)
      }
    }
  }

  val LogsFilled: ImageVector by lazy {
    vector("CouiLogsFilled") {
      fillEvenOdd {
        roundRect(3.2f, 3f, 17.6f, 18f, 2.4f)
        roundRect(7f, 7.3f, 10f, 1.4f, 0.7f)
        roundRect(7f, 11.3f, 10f, 1.4f, 0.7f)
        roundRect(7f, 15.3f, 6.6f, 1.4f, 0.7f)
      }
    }
  }

  val Refresh: ImageVector by lazy {
    vector("CouiRefresh") {
      stroke(1.9f) {
        moveTo(21.5f, 12f)
        curveTo(21.5f, 17.247f, 17.247f, 21.5f, 12f, 21.5f)
        curveTo(6.753f, 21.5f, 2.5f, 17.247f, 2.5f, 12f)
        curveTo(2.5f, 6.753f, 6.753f, 2.5f, 12f, 2.5f)
        curveTo(15.02f, 2.5f, 17.72f, 3.93f, 19.35f, 6.35f)
        moveTo(21.2f, 2.8f)
        lineTo(21.2f, 8.2f)
        lineTo(15.8f, 8.2f)
      }
    }
  }

  val Update: ImageVector by lazy {
    vector("CouiUpdate") {
      stroke(1.9f) {
        moveTo(21.5f, 12f)
        curveTo(21.5f, 17.247f, 17.247f, 21.5f, 12f, 21.5f)
        curveTo(6.753f, 21.5f, 2.5f, 17.247f, 2.5f, 12f)
        curveTo(2.5f, 6.753f, 6.753f, 2.5f, 12f, 2.5f)
        curveTo(17.247f, 2.5f, 21.5f, 6.753f, 21.5f, 12f)
        close()
        moveTo(12f, 6.6f)
        lineTo(12f, 16.2f)
        moveTo(8f, 12.2f)
        lineTo(12f, 16.2f)
        lineTo(16f, 12.2f)
      }
    }
  }

  val Download: ImageVector by lazy {
    vector("CouiDownload") {
      stroke(1.9f) {
        moveTo(12f, 2.8f)
        lineTo(12f, 15.6f)
        moveTo(6.6f, 10.2f)
        lineTo(12f, 15.6f)
        lineTo(17.4f, 10.2f)
        moveTo(3f, 20.2f)
        lineTo(21f, 20.2f)
      }
    }
  }

  val Import: ImageVector by lazy {
    vector("CouiImport") {
      stroke(1.9f) {
        moveTo(12f, 15.6f)
        lineTo(12f, 3.2f)
        moveTo(6.6f, 8.6f)
        lineTo(12f, 3.2f)
        lineTo(17.4f, 8.6f)
        moveTo(3f, 20.2f)
        lineTo(21f, 20.2f)
      }
    }
  }

  val File: ImageVector by lazy {
    vector("CouiFile") {
      stroke(1.8f) {
        moveTo(6.2f, 2.8f)
        lineTo(14.3f, 2.8f)
        lineTo(19.8f, 8.3f)
        lineTo(19.8f, 19.4f)
        quadTo(19.8f, 21.2f, 18f, 21.2f)
        lineTo(6f, 21.2f)
        quadTo(4.2f, 21.2f, 4.2f, 19.4f)
        lineTo(4.2f, 4.6f)
        quadTo(4.2f, 2.8f, 6.2f, 2.8f)
        close()
        moveTo(14.3f, 2.8f)
        lineTo(14.3f, 8.3f)
        lineTo(19.8f, 8.3f)
      }
    }
  }

  val Folder: ImageVector by lazy {
    vector("CouiFolder") {
      fill {
        moveTo(2.6f, 6.4f)
        quadTo(2.6f, 4f, 5f, 4f)
        lineTo(9.3f, 4f)
        lineTo(11.6f, 6.4f)
        lineTo(19f, 6.4f)
        quadTo(21.4f, 6.4f, 21.4f, 8.8f)
        lineTo(21.4f, 17.6f)
        quadTo(21.4f, 20f, 19f, 20f)
        lineTo(5f, 20f)
        quadTo(2.6f, 20f, 2.6f, 17.6f)
        close()
      }
    }
  }

  val SelectAll: ImageVector by lazy {
    vector("CouiSelectAll") {
      stroke(1.8f) {
        moveTo(2.8f, 6f)
        lineTo(5f, 8.2f)
        lineTo(8.8f, 4.4f)
        moveTo(11.2f, 6.2f)
        lineTo(21.2f, 6.2f)
        moveTo(2.8f, 11.8f)
        lineTo(5f, 14f)
        lineTo(8.8f, 10.2f)
        moveTo(11.2f, 12f)
        lineTo(21.2f, 12f)
        moveTo(2.8f, 17.6f)
        lineTo(5f, 19.8f)
        lineTo(8.8f, 16f)
        moveTo(11.2f, 17.8f)
        lineTo(21.2f, 17.8f)
      }
    }
  }

  val Toggle: ImageVector by lazy {
    vector("CouiToggle") {
      stroke(1.9f) {
        moveTo(9f, 6.5f)
        lineTo(15f, 6.5f)
        quadTo(21.5f, 6.5f, 21.5f, 12f)
        quadTo(21.5f, 17.5f, 15f, 17.5f)
        lineTo(9f, 17.5f)
        quadTo(2.5f, 17.5f, 2.5f, 12f)
        quadTo(2.5f, 6.5f, 9f, 6.5f)
        close()
      }
      stroke(4.2f) {
        moveTo(15.6f, 12f)
        lineTo(15.7f, 12f)
      }
    }
  }

  val Tag: ImageVector by lazy {
    vector("CouiTag") {
      stroke(1.8f) {
        moveTo(3.3f, 4.5f)
        lineTo(10.5f, 4.5f)
        lineTo(20.7f, 14.7f)
        lineTo(14.7f, 20.7f)
        lineTo(4.5f, 10.5f)
        close()
      }
      stroke(2.8f) {
        moveTo(8.2f, 8.8f)
        lineTo(8.3f, 8.8f)
      }
    }
  }

  val TopBar: ImageVector by lazy {
    vector("CouiTopBar") {
      stroke(1.8f) {
        roundRect(2.8f, 3.5f, 18.4f, 17f, 2.6f)
        moveTo(3.2f, 9.3f)
        lineTo(20.8f, 9.3f)
      }
    }
  }
}

private fun ImageVector.Builder.fillEvenOdd(
    block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
) {
  path(
      fill = SolidColor(Color.Black),
      pathFillType = PathFillType.EvenOdd,
      pathBuilder = block,
  )
}

private fun androidx.compose.ui.graphics.vector.PathBuilder.roundRect(
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    radius: Float,
) {
  moveTo(x + radius, y)
  lineTo(x + width - radius, y)
  quadTo(x + width, y, x + width, y + radius)
  lineTo(x + width, y + height - radius)
  quadTo(x + width, y + height, x + width - radius, y + height)
  lineTo(x + radius, y + height)
  quadTo(x, y + height, x, y + height - radius)
  lineTo(x, y + radius)
  quadTo(x, y, x + radius, y)
  close()
}

private fun vector(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
    ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        .apply(block)
        .build()

private fun ImageVector.Builder.stroke(
    width: Float,
    block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
) {
  path(
      fill = null,
      stroke = SolidColor(Color.Black),
      strokeLineWidth = width,
      strokeLineCap = StrokeCap.Round,
      strokeLineJoin = StrokeJoin.Round,
      pathBuilder = block,
  )
}

private fun ImageVector.Builder.fill(
    block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
) {
  path(fill = SolidColor(Color.Black), pathBuilder = block)
}
