package org.srx.manager.ui.theme

import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.AddWindow
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Background
import top.yukonga.miuix.kmp.icon.symbol.CallOutMenu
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
import top.yukonga.miuix.kmp.icon.symbol.Weeks
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * 全站图标的唯一来源。
 *
 * miuix 0.9.5-rc03 起 `MiuixIcons.Glass` / `MiuixIcons.Basic` 命名空间被移除，图标统一走
 * `miuix-icons-symbol`（HyperOS Symbols 可变字体，`wght` 150–700）。绝大多数调用点（NavigationBarItem、Icon、
 * RoundIconAction 等）只接受 `ImageVector`，所以在入口处用 [toImageVector] 固化成静态矢量， 字重集中在这一个文件里调，调用点不必关心 Symbol
 * 的可变字重机制。
 */
object SrxIcons {
  /** 全站统一的图标字重。取 Regular（330）与原先 glass 线性图标的观感最接近。 */
  private val Weight: Float = SymbolWeights.Regular

  val Grid: ImageVector = MiuixIcons.Symbol.GridView.toImageVector(Weight)
  val List: ImageVector = MiuixIcons.Symbol.ListView.toImageVector(Weight)
  val Notes: ImageVector = MiuixIcons.Symbol.Notes.toImageVector(Weight)
  val Settings: ImageVector = MiuixIcons.Symbol.Settings.toImageVector(Weight)

  val Ok: ImageVector = MiuixIcons.Symbol.Ok.toImageVector(Weight)
  val Close: ImageVector = MiuixIcons.Symbol.Close1.toImageVector(Weight)
  val Back: ImageVector = MiuixIcons.Symbol.Back.toImageVector(Weight)
  // Eta 的顶栏返回是 ChevronBackward（细箭头），不是整条横线的 Back。
  val BackChevron: ImageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(Weight)
  val ChevronForward: ImageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(Weight)
  val ExpandMore: ImageVector = MiuixIcons.Symbol.ExpandMore1.toImageVector(Weight)

  val Add: ImageVector = MiuixIcons.Symbol.Add.toImageVector(Weight)
  val Delete: ImageVector = MiuixIcons.Symbol.Delete.toImageVector(Weight)
  val Tune: ImageVector = MiuixIcons.Symbol.Tune.toImageVector(Weight)
  val SelectAll: ImageVector = MiuixIcons.Symbol.SelectAll.toImageVector(Weight)

  val Refresh: ImageVector = MiuixIcons.Symbol.Refresh.toImageVector(Weight)
  val Update: ImageVector = MiuixIcons.Symbol.Update.toImageVector(Weight)
  val Download: ImageVector = MiuixIcons.Symbol.Download.toImageVector(Weight)
  val Import: ImageVector = MiuixIcons.Symbol.Import.toImageVector(Weight)

  val File: ImageVector = MiuixIcons.Symbol.File.toImageVector(Weight)
  val Info: ImageVector = MiuixIcons.Symbol.Info.toImageVector(Weight)
  val Lock: ImageVector = MiuixIcons.Symbol.Lock.toImageVector(Weight)
  val Search: ImageVector = MiuixIcons.Symbol.Search.toImageVector(Weight)
  val AddWindow: ImageVector = MiuixIcons.Symbol.AddWindow.toImageVector(Weight)
  val Folder: ImageVector = MiuixIcons.Symbol.Folder.toImageVector(Weight)
  val Security2: ImageVector = MiuixIcons.Symbol.Security2.toImageVector(Weight)
  val ToggleControlShortcut: ImageVector =
      MiuixIcons.Symbol.ToggleControlShortcut.toImageVector(Weight)
  val Widget: ImageVector = MiuixIcons.Symbol.Widget.toImageVector(Weight)
  val Background: ImageVector = MiuixIcons.Symbol.Background.toImageVector(Weight)
  val PaperTexture: ImageVector = MiuixIcons.Symbol.PaperTexture.toImageVector(Weight)
  val Weeks: ImageVector = MiuixIcons.Symbol.Weeks.toImageVector(Weight)
  val PadDevice: ImageVector = MiuixIcons.Symbol.PadDevice.toImageVector(Weight)
  val CallOutMenu: ImageVector = MiuixIcons.Symbol.CallOutMenu.toImageVector(Weight)
  val SwapSmallWindows: ImageVector = MiuixIcons.Symbol.SwapSmallWindows.toImageVector(Weight)
  val FitToScreen: ImageVector = MiuixIcons.Symbol.FitToScreen.toImageVector(Weight)
  val MultiScreen: ImageVector = MiuixIcons.Symbol.MultiScreen.toImageVector(Weight)
  val User: ImageVector = MiuixIcons.Symbol.Contacts.toImageVector(Weight)
  val Cycle: ImageVector = MiuixIcons.Symbol.Cycle.toImageVector(Weight)
  // 新建/编辑类动作（新建模板）：与"新增一条"的加号区分开。
  val CopyEdit: ImageVector = MiuixIcons.Symbol.CopyEditPoint.toImageVector(Weight)
  val SplitScreenHorizontal: ImageVector =
      MiuixIcons.Symbol.IcSplitScreenHorizontal.toImageVector(Weight)
  val Stylus: ImageVector = MiuixIcons.Symbol.Stylus.toImageVector(Weight)
  val Tags: ImageVector = MiuixIcons.Symbol.Tags.toImageVector(Weight)
  val TopNavigation: ImageVector = MiuixIcons.Symbol.TopNavigation.toImageVector(Weight)
  val LeftSplitScreen1: ImageVector = MiuixIcons.Symbol.LeftSplitScreen1.toImageVector(Weight)
  val LeftSplitScreen2: ImageVector = MiuixIcons.Symbol.LeftSplitScreen2.toImageVector(Weight)
}
